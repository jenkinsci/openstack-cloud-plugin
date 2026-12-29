package jenkins.plugins.openstack.compute;

import static hudson.model.Label.get;
import static java.util.Collections.emptyList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import hudson.Launcher;
import hudson.XmlFile;
import hudson.model.AbstractBuild;
import hudson.model.AsyncPeriodicWork;
import hudson.model.BuildListener;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.model.User;
import hudson.node_monitors.DiskSpaceMonitorDescriptor;
import hudson.slaves.OfflineCause;
import hudson.util.FormValidation;
import hudson.util.OneShotEvent;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.CheckForNull;
import javax.annotation.Nonnull;
import jenkins.model.InterruptedBuildAction;
import jenkins.model.Jenkins;
import jenkins.plugins.openstack.PluginTestRule;
import jenkins.plugins.openstack.compute.auth.OpenstackCredential;
import jenkins.plugins.openstack.compute.internal.DestroyMachine;
import jenkins.plugins.openstack.compute.internal.Openstack;
import jenkins.plugins.openstack.compute.slaveopts.LauncherFactory;
import org.hamcrest.Matchers;
import org.jenkinsci.plugins.resourcedisposer.AsyncResourceDisposer;
import org.junit.Ignore;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.TestBuilder;
import org.openstack4j.api.exceptions.ConnectionException;
import org.openstack4j.model.compute.Server;

/**
 * @author ogondza.
 */
public class JCloudsCleanupThreadTest {
    private static final Logger LOGGER = Logger.getLogger(JCloudsCleanupThreadTest.class.getName());

    @Rule
    public PluginTestRule j = new PluginTestRule();

    @Test
    public void keepPreviouslyConnectedAgentAfterChannelTermination() throws Exception {
        SlaveOptions options = SlaveOptions.builder()
                .launcherFactory(LauncherFactory.JNLP.JNLP)
                .fsRoot(j.jenkins.getRootDir().toPath().resolve("agent").toString())
                .disconnectGraceHours(4)
                .build();
        JCloudsCloud cloud =
                j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(options, j.dummySlaveTemplate("label")));
        JCloudsComputer computer = j.provision(cloud, "label").getComputer();
        JCloudsSlave node = computer.getNode();
        assertNotNull(node);
        assertFalse(node.hasDisconnectGracePeriod());

        computer.disconnect(new OfflineCause.ChannelTermination(new IOException("Lost connection")))
                .get(10, TimeUnit.SECONDS);
        assertTrue(node.hasDisconnectGracePeriod());

        Server server = cloud.getOpenstack().getServerById(node.getServerId());
        when(server.getStatus()).thenReturn(Server.Status.PAUSED);
        assertTrue(readSavedAgent(node).hasDisconnectGracePeriod());

        // The pending deletion marker can replace the channel termination cause.
        computer.setPendingDelete(true);
        j.triggerOpenstackSlaveCleanup();
        assertNotNull(j.jenkins.getComputer(computer.getName()));
        assertNotNull(cloud.getOpenstack().getServerById(node.getServerId()));
        assertEquals(
                org.jenkinsci.plugins.resourcedisposer.Disposable.State.TO_DISPOSE,
                new DestroyMachine(cloud.name, node.getServerId()).dispose());
    }

    @Test
    public void scheduledTerminationPreventsNewGracePeriod() throws Exception {
        JCloudsComputer computer = provisionAgentWithGracePeriod().getComputer();
        JCloudsSlave node = computer.getNode();
        assertNotNull(node);
        computer.doScheduleTermination();
        assertTrue(computer.isPendingDelete());

        computer.disconnect(new OfflineCause.ChannelTermination(new IOException("Lost connection")))
                .get(10, TimeUnit.SECONDS);

        assertFalse(node.hasDisconnectGracePeriod());
    }

    @Test
    public void savesGraceDeadlineAndResetsItOnReconnect() throws Exception {
        JCloudsSlave node = provisionAgentWithGracePeriod();
        JCloudsComputer computer = node.getComputer();
        var deadline = JCloudsSlave.class.getDeclaredField("disconnectGraceDeadline");
        deadline.setAccessible(true);
        var firstLoss = new OfflineCause.ChannelTermination(new IOException("First connection loss"));
        computer.disconnect(firstLoss).get(10, TimeUnit.SECONDS);
        long firstDeadline = deadline.getLong(readSavedAgent(node));
        assertEquals(deadline.getLong(node), firstDeadline);
        assertTrue(firstDeadline >= firstLoss.getTimestamp() + TimeUnit.HOURS.toMillis(1));

        j.stopJnlpSlave(computer.getName());
        j.connectJnlpSlave(computer.getName());
        // The channel can be visible before the online listener finishes saving.
        long reconnectTimeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (deadline.getLong(readSavedAgent(node)) != 0 && System.nanoTime() < reconnectTimeout) {
            Thread.sleep(100);
        }
        assertTrue(computer.isOnline());
        assertEquals(0, deadline.getLong(readSavedAgent(node)));

        var nextLoss = new OfflineCause.ChannelTermination(new IOException("Second connection loss"));
        computer.disconnect(nextLoss).get(10, TimeUnit.SECONDS);
        long nextDeadline = deadline.getLong(readSavedAgent(node));
        assertEquals(deadline.getLong(node), nextDeadline);
        assertTrue(nextDeadline >= nextLoss.getTimestamp() + TimeUnit.HOURS.toMillis(1));
        assertTrue(nextDeadline > firstDeadline);
    }

    private JCloudsSlave readSavedAgent(JCloudsSlave node) throws IOException {
        var config = j.jenkins
                .getRootDir()
                .toPath()
                .resolve("nodes")
                .resolve(node.getNodeName())
                .resolve("config.xml");
        return (JCloudsSlave) new XmlFile(Jenkins.XSTREAM2, config.toFile()).read();
    }

    @Test
    public void cleanupObservesDisconnectBeforeOfflineListener() throws Exception {
        JCloudsSlave node = provisionAgentWithGracePeriod();
        JCloudsComputer computer = mock(JCloudsComputer.class);
        var cause = new OfflineCause.ChannelTermination(new IOException("Listener has not run yet"));
        when(computer.getConnectedSince()).thenReturn(1L);
        when(computer.getChannelOfflineCause()).thenReturn(cause);

        assertFalse(node.claimCleanupDeletion(computer));
        assertTrue(readSavedAgent(node).hasDisconnectGracePeriod());
    }

    @Test
    public void cleanupRechecksDisconnectAfterInspectingOfflineCause() throws Exception {
        JCloudsSlave node = provisionAgentWithGracePeriod();
        JCloudsComputer computer = mock(JCloudsComputer.class);
        var cause = new OfflineCause.ChannelTermination(new IOException("Connection lost during cleanup"));
        when(computer.getConnectedSince()).thenReturn(1L);
        when(computer.getChannelOfflineCause()).thenReturn(null, cause);

        assertFalse(node.claimCleanupDeletion(computer));
        assertTrue(readSavedAgent(node).hasDisconnectGracePeriod());
    }

    @Test
    public void committedCleanupDoesNotStartGracePeriodAndCanBeRetried() throws Exception {
        JCloudsSlave node = provisionAgentWithGracePeriod();
        JCloudsComputer computer = node.getComputer();
        computer.doScheduleTermination();
        assertTrue(node.claimCleanupDeletion(computer));
        assertFalse(node.claimCleanupDeletion(computer));
        computer.setPendingDelete(false);

        var listener = new JCloudsSlave.DisconnectGraceListener();
        var cause = new OfflineCause.ChannelTermination(new IOException("Deletion already committed"));
        listener.onOffline(computer, cause);
        assertFalse(node.hasDisconnectGracePeriod());

        node.releaseCleanupDeletion();
        listener.onOffline(computer, cause);
        assertTrue(readSavedAgent(node).hasDisconnectGracePeriod());
    }

    @Test
    public void cleanUpDisconnectedAgentAfterGracePeriodExpires() throws Exception {
        JCloudsSlave node = provisionAgentWithGracePeriod();
        JCloudsComputer computer = node.getComputer();
        computer.disconnect(new OfflineCause.ChannelTermination(new IOException("Lost connection")))
                .get(10, TimeUnit.SECONDS);
        assertTrue(node.hasDisconnectGracePeriod());
        // Move the persisted deadline into the past without waiting an hour.
        var deadline = JCloudsSlave.class.getDeclaredField("disconnectGraceDeadline");
        deadline.setAccessible(true);
        deadline.setLong(node, System.currentTimeMillis() - 1);
        assertTrue(node.hasExpiredDisconnectGracePeriod());
        j.triggerOpenstackSlaveCleanup();
        assertNull(j.jenkins.getComputer(computer.getName()));
    }

    private JCloudsSlave provisionAgentWithGracePeriod() throws Exception {
        SlaveOptions options = SlaveOptions.builder()
                .launcherFactory(LauncherFactory.JNLP.JNLP)
                .fsRoot(j.jenkins.getRootDir().toPath().resolve("agent").toString())
                .disconnectGraceHours(1)
                .build();
        JCloudsCloud cloud =
                j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(options, j.dummySlaveTemplate("label")));
        return j.provision(cloud, "label");
    }

    @Test
    public void discardTemporarilyOfflineSlave() throws Exception {
        JCloudsCloud cloud = j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(j.dummySlaveTemplate("label")));
        cloud.setCleanfreq(2);
        JCloudsComputer computer = j.provision(cloud, "label").getComputer();

        TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();
        assertNotNull(j.jenkins.getComputer(computer.getDisplayName()));

        computer.setTemporarilyOffline(true, new DiskSpaceMonitorDescriptor.DiskSpace("/fake", 42));

        TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();
        assertNull(
                AsyncResourceDisposer.get().getBacklog().toString(), j.jenkins.getComputer(computer.getDisplayName()));
    }

    @Test
    public void discardDisconnectedSlave() throws Exception {
        JCloudsCloud cloud = j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(j.dummySlaveTemplate("label")));
        cloud.setCleanfreq(2); // dont run during tests
        JCloudsComputer computer = j.provision(cloud, "label").getComputer();

        TimeUnit.SECONDS.sleep(4); // 4 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();
        assertNotNull(j.jenkins.getComputer(computer.getDisplayName()));

        computer.disconnect(new OfflineCause.ChannelTermination(new IOException("Broken badly")));
        assertNotNull(j.jenkins.getComputer(computer.getDisplayName()));

        TimeUnit.SECONDS.sleep(4); // 4 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();
        assertNull(
                AsyncResourceDisposer.get().getBacklog().toString(), j.jenkins.getComputer(computer.getDisplayName()));
    }

    @Test
    @Issue("JENKINS-50313")
    @Ignore("Not jet fixed")
    public void doNotDiscardDisconnectedSlaveTemporarilyOfflineBySomeone() throws Exception {
        JCloudsCloud cloud = j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(j.dummySlaveTemplate("label")));
        cloud.setCleanfreq(2);
        JCloudsComputer computer = j.provision(cloud, "label").getComputer();

        TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();
        assertNotNull(j.jenkins.getComputer(computer.getDisplayName()));

        computer.setTemporarilyOffline(true, new OfflineCause.UserCause(User.current(), "For testing"));
        computer.disconnect(new OfflineCause.ChannelTermination(new IOException("Broken badly")));
        assertNotNull(j.jenkins.getComputer(computer.getDisplayName()));

        TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();
        assertNotNull(
                AsyncResourceDisposer.get().getBacklog().toString(), j.jenkins.getComputer(computer.getDisplayName()));
    }

    @Test
    public void doNotDeleteSlaveThatIsNotIdle() throws Exception {
        JCloudsCloud cloud = j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(j.dummySlaveTemplate("label")));
        cloud.setCleanfreq(2);
        JCloudsSlave slave = j.provision(cloud, "label");
        JCloudsComputer computer = slave.getComputer();

        final BuildBlocker blocker = new BuildBlocker();

        FreeStyleProject p = j.createFreeStyleProject();
        p.setAssignedNode(slave);
        p.getBuildersList().add(blocker);
        FreeStyleBuild build = p.scheduleBuild2(0).waitForStart();
        blocker.enter.block();
        assertTrue(build.isBuilding());
        assertEquals(build.getBuiltOn(), slave);

        //noinspection ThrowableNotThrown
        computer.doScheduleTermination();

        TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();

        assertTrue(build.isBuilding());
        assertEquals(slave, j.jenkins.getNode(slave.getDisplayName()));

        blocker.exit.signal();
        j.waitUntilNoActivity();

        assertFalse(build.isBuilding());
        j.assertBuildStatus(Result.SUCCESS, build);

        TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();

        assertNull(j.jenkins.getNode(slave.getDisplayName()));
    }

    @Test
    public void deleteMachinesNotConnectedToAnySlave() {
        try {
            JCloudsCloud cloud = j.dummyCloud();
            cloud.setCleanfreq(2);
            Server server = mock(Server.class);
            when(server.getId()).thenReturn("424242");
            when(server.getMetadata())
                    .thenReturn(Collections.singletonMap(
                            ServerScope.METADATA_KEY, new ServerScope.Build("deleted:42").toString()));
            Openstack os = cloud.getOpenstack();
            when(os.getServerById(eq("424242"))).thenReturn(server);
            when(os.getRunningNodes()).thenReturn(Collections.singletonList(server));

            TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
            j.triggerOpenstackSlaveCleanup();

            verify(os).destroyServer(server);
        } catch (Exception ex) {
            LOGGER.log(Level.WARNING, "Unable to delete leaked fips");
        }
    }

    @Test
    public void deleteLeakedFip() {
        try {
            JCloudsCloud cloud = j.dummyCloud();
            Openstack os = cloud.getOpenstack();
            when(os.getFreeFipIds()).thenReturn(Arrays.asList("leaked1", "leaked2"));

            TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
            j.triggerOpenstackSlaveCleanup();

            verify(os).destroyFip("leaked1");
            verify(os).destroyFip("leaked2");
        } catch (Exception ex) {
            LOGGER.log(Level.WARNING, "Unable to delete leaked fips");
        }
    }

    @Test
    public void terminateNodeWithoutServer() throws Exception {
        JCloudsCloud cloud = j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(j.dummySlaveTemplate("label")));
        cloud.setCleanfreq(2);
        Openstack os = cloud.getOpenstack();

        FreeStyleProject p = j.createFreeStyleProject();
        p.setAssignedLabel(get("label"));
        BuildBlocker blocker = new BuildBlocker();
        p.getBuildersList().add(blocker);

        FreeStyleBuild build = p.scheduleBuild2(0).getStartCondition().get();
        blocker.enter.block();
        assertTrue(build.isBuilding());

        when(os.getRunningNodes()).thenReturn(emptyList());
        String serverId = JCloudsComputer.getAll().get(0).getNode().getServerId();
        doThrow(new NoSuchElementException()).when(os).getServerById(eq(serverId));

        TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();

        j.waitUntilNoActivity();
        j.assertBuildStatus(Result.ABORTED, build);
        assertThat(
                build.getAction(InterruptedBuildAction.class).getCauses().get(0).getShortDescription(),
                startsWith("OpenStack server (" + serverId + ") is not running for computer "));
    }

    @Test
    public void terminateNodeWithShutoffServer() throws Exception {
        JCloudsCloud cloud = j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(j.dummySlaveTemplate(
                j.defaultSlaveOptions()
                        .getBuilder()
                        .retentionTime(0)
                        .instancesMin(1)
                        .instanceCap(1)
                        .build(),
                "label")));
        cloud.setCleanfreq(2);
        Openstack os = cloud.getOpenstack();

        FreeStyleProject p = j.createFreeStyleProject();
        p.setAssignedLabel(get("label"));
        BuildBlocker blocker = new BuildBlocker();
        p.getBuildersList().add(blocker);

        FreeStyleBuild build = p.scheduleBuild2(0).getStartCondition().get();
        blocker.enter.block();
        assertTrue(build.isBuilding());

        List<Server> runningNodes = os.getRunningNodes();
        assertEquals(1, runningNodes.size());
        Server builtOn = runningNodes.get(0);

        // Server shut off
        when(os.getRunningNodes()).thenReturn(emptyList());
        when(builtOn.getStatus()).thenReturn(Server.Status.SHUTOFF);

        TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();

        j.waitUntilNoActivity();
        j.assertBuildStatus(Result.ABORTED, build);
        assertThat(
                build.getAction(InterruptedBuildAction.class).getCauses().get(0).getShortDescription(),
                startsWith("OpenStack server (" + builtOn.getId() + ") is not running for computer "));
    }

    @Test
    @Issue("jenkinsci/openstack-cloud-plugin#149")
    public void doNotTerminateNodeThatIsBeingProvisioned() throws Exception {
        // Simulate node stuck launching
        SlaveOptions options = j.defaultSlaveOptions()
                .getBuilder()
                .launcherFactory(LauncherFactory.JNLP.JNLP)
                .instanceCap(1)
                .build();
        JCloudsCloud cloud =
                j.configureSlaveProvisioningWithFloatingIP(j.dummyCloud(options, j.dummySlaveTemplate("label")));
        cloud.setCleanfreq(2);

        FreeStyleProject p = j.createFreeStyleProject();
        p.setAssignedLabel(get("label"));
        p.scheduleBuild2(0);

        Thread.sleep(2000); // For cloud to kick the machine while build is enqueued

        assertThat(j.jenkins.getNodes(), Matchers.iterableWithSize(1));

        TimeUnit.SECONDS.sleep(3); // 3 seconds in order to go over cleanFreq
        j.triggerOpenstackSlaveCleanup();

        assertThat(j.jenkins.getNodes(), Matchers.iterableWithSize(1));
    }

    @Test
    @Issue("JENKINS-76136")
    public void failingCloudUpdatesLastCleanTimeAndDoesNotBlockHealthyCloud() throws Exception {
        String credentialsId = j.dummyCredentials();
        Openstack failingOs = mock(Openstack.class);
        Openstack healthyOs = mock(Openstack.class);
        when(failingOs.getRunningNodes())
                .thenThrow(new ConnectionException("timed out", 0, new IOException("timed out")));
        when(healthyOs.getRunningNodes()).thenReturn(emptyList());
        when(healthyOs.getFreeFipIds()).thenReturn(Collections.singletonList("leaked-healthy"));

        Openstack.FactoryEP.replace(new Openstack.FactoryEP() {
            @Override
            public @Nonnull Openstack getOpenstack(
                    @Nonnull String endPointUrl,
                    boolean ignoreSsl,
                    @Nonnull OpenstackCredential openstackCredential,
                    @CheckForNull String region,
                    @Nonnull long cleanfreq)
                    throws FormValidation {
                return "https://failing.example".equals(endPointUrl) ? failingOs : healthyOs;
            }
        });

        JCloudsCloud failingCloud = new JCloudsCloud(
                "failing-cloud",
                "https://failing.example",
                false,
                "zone",
                60,
                j.defaultSlaveOptions(),
                emptyList(),
                credentialsId);
        JCloudsCloud healthyCloud = new JCloudsCloud(
                "healthy-cloud",
                "https://healthy.example",
                false,
                "zone",
                60,
                j.defaultSlaveOptions(),
                emptyList(),
                credentialsId);
        failingCloud.setLastCleanTime(0);
        healthyCloud.setLastCleanTime(0);
        j.jenkins.clouds.add(failingCloud);
        j.jenkins.clouds.add(healthyCloud);

        JCloudsCleanupThread cleanup =
                j.jenkins.getExtensionList(AsyncPeriodicWork.class).get(JCloudsCleanupThread.class);
        cleanup.execute(TaskListener.NULL);

        verify(healthyOs).destroyFip("leaked-healthy");
        assertTrue(failingCloud.getLastCleanTime() > 0);
        assertTrue(healthyCloud.getLastCleanTime() > 0);

        cleanup.execute(TaskListener.NULL);
        verify(failingOs, times(1)).getRunningNodes();
        verify(healthyOs, times(1)).getRunningNodes();
    }

    @Test
    @Issue("JENKINS-76136")
    public void cleanOrphanedFipsContinuesAfterCloudWithNoLeakedFips() throws Exception {
        String credentialsId = j.dummyCredentials();
        Openstack os1 = mock(Openstack.class);
        Openstack os2 = mock(Openstack.class);
        when(os1.getRunningNodes()).thenReturn(emptyList());
        when(os1.getFreeFipIds()).thenReturn(emptyList());
        when(os2.getRunningNodes()).thenReturn(emptyList());
        when(os2.getFreeFipIds()).thenReturn(Collections.singletonList("leaked-2"));

        Openstack.FactoryEP.replace(new Openstack.FactoryEP() {
            @Override
            public @Nonnull Openstack getOpenstack(
                    @Nonnull String endPointUrl,
                    boolean ignoreSsl,
                    @Nonnull OpenstackCredential openstackCredential,
                    @CheckForNull String region,
                    @Nonnull long cleanfreq)
                    throws FormValidation {
                return "https://one.example".equals(endPointUrl) ? os1 : os2;
            }
        });

        j.jenkins.clouds.add(new JCloudsCloud(
                "cloud-1",
                "https://one.example",
                false,
                "zone",
                60,
                j.defaultSlaveOptions(),
                emptyList(),
                credentialsId));
        j.jenkins.clouds.add(new JCloudsCloud(
                "cloud-2",
                "https://two.example",
                false,
                "zone",
                60,
                j.defaultSlaveOptions(),
                emptyList(),
                credentialsId));

        j.triggerOpenstackSlaveCleanup();

        verify(os2).destroyFip("leaked-2");
    }

    @Test
    @Issue("JENKINS-76136")
    public void orphanedComputerWithoutCloudDoesNotAbortCleanupForOtherClouds() throws Exception {
        JCloudsCloud deletedCloud =
                j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(j.dummySlaveTemplate("orphan-label")));
        FreeStyleProject p = j.createFreeStyleProject();
        p.setAssignedLabel(get("orphan-label"));
        BuildBlocker blocker = new BuildBlocker();
        p.getBuildersList().add(blocker);

        FreeStyleBuild build = p.scheduleBuild2(0).getStartCondition().get();
        blocker.enter.block();
        try {
            assertTrue(build.isBuilding());

            j.jenkins.clouds.remove(deletedCloud);

            String credentialsId = j.dummyCredentials();
            Openstack healthyOs = j.fakeOpenstackFactory();
            when(healthyOs.getRunningNodes()).thenReturn(emptyList());
            when(healthyOs.getFreeFipIds()).thenReturn(Collections.singletonList("leaked-after-orphan"));
            JCloudsCloud healthyCloud = new JCloudsCloud(
                    "healthy-cloud",
                    "https://healthy.example",
                    false,
                    "zone",
                    60,
                    j.defaultSlaveOptions(),
                    emptyList(),
                    credentialsId);
            healthyCloud.setLastCleanTime(0);
            j.jenkins.clouds.add(healthyCloud);

            JCloudsCleanupThread cleanup =
                    j.jenkins.getExtensionList(AsyncPeriodicWork.class).get(JCloudsCleanupThread.class);
            cleanup.execute(TaskListener.NULL);

            verify(healthyOs).destroyFip("leaked-after-orphan");
            assertTrue(build.isBuilding());
        } finally {
            blocker.signalDone();
            j.waitUntilNoActivity();
        }
    }

    @Test
    @Issue("JENKINS-76136")
    public void transientServerLookupFailureDoesNotAbortBuildAndUpdatesLastCleanTime() throws Exception {
        JCloudsCloud cloud = j.configureSlaveLaunchingWithFloatingIP(j.dummyCloud(j.dummySlaveTemplate("label")));
        cloud.setCleanfreq(60);
        Openstack os = cloud.getOpenstack();

        FreeStyleProject p = j.createFreeStyleProject();
        p.setAssignedLabel(get("label"));
        BuildBlocker blocker = new BuildBlocker();
        p.getBuildersList().add(blocker);

        FreeStyleBuild build = p.scheduleBuild2(0).getStartCondition().get();
        blocker.enter.block();
        try {
            assertTrue(build.isBuilding());

            when(os.getRunningNodes()).thenReturn(emptyList());
            String serverId = JCloudsComputer.getAll().get(0).getNode().getServerId();
            doThrow(new ConnectionException("timed out", 0, new IOException("timed out")))
                    .when(os)
                    .getServerById(eq(serverId));

            cloud.setLastCleanTime(0);
            JCloudsCleanupThread cleanup =
                    j.jenkins.getExtensionList(AsyncPeriodicWork.class).get(JCloudsCleanupThread.class);
            cleanup.execute(TaskListener.NULL);

            assertTrue(build.isBuilding());
            assertTrue(cloud.getLastCleanTime() > 0);
        } finally {
            blocker.signalDone();
            j.waitUntilNoActivity();
        }
    }

    @Test
    @Issue("JENKINS-76136")
    public void recurrencePeriodMatchesMinimumCleanFrequency() {
        assertEquals(TimeUnit.SECONDS.toMillis(10), JCloudsCleanupThread.recurrencePeriod(false));
        assertEquals(Long.MAX_VALUE, JCloudsCleanupThread.recurrencePeriod(true));
    }

    @Test
    @Issue("JENKINS-76136")
    public void legacyConfigWithoutCleanfreqDefaultsToTenSeconds() throws Exception {
        String credentialsId = j.dummyCredentials();
        JCloudsCloud original = new JCloudsCloud(
                "legacy-cloud",
                "https://legacy.example",
                false,
                "zone",
                60,
                j.defaultSlaveOptions(),
                emptyList(),
                credentialsId);
        String xmlWithoutCleanfreq = Jenkins.XSTREAM2
                .toXML(original)
                .replaceAll("<cleanfreq>.*?</cleanfreq>", "")
                .replaceAll("<lastCleanTime>.*?</lastCleanTime>", "");

        JCloudsCloud deserialized = (JCloudsCloud) Jenkins.XSTREAM2.fromXML(xmlWithoutCleanfreq);
        assertEquals(10L, deserialized.getCleanfreq());
    }

    public static class BuildBlocker extends TestBuilder {
        private final OneShotEvent enter = new OneShotEvent();
        private final OneShotEvent exit = new OneShotEvent();

        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener)
                throws InterruptedException {
            enter.signal();
            exit.block();
            return true;
        }

        public void awaitStarted() throws InterruptedException {
            enter.block();
        }

        public void signalDone() {
            exit.signal();
        }
    }
}
