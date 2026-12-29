package jenkins.plugins.openstack.compute;

import hudson.Extension;
import hudson.Functions;
import hudson.model.AsyncPeriodicWork;
import hudson.model.Executor;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.slaves.Cloud;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.CheckForNull;
import javax.annotation.Nonnull;
import jenkins.model.CauseOfInterruption;
import jenkins.model.Jenkins;
import jenkins.plugins.openstack.compute.internal.DestroyMachine;
import jenkins.plugins.openstack.compute.internal.Openstack;
import org.jenkinsci.plugins.resourcedisposer.AsyncResourceDisposer;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.openstack4j.model.compute.Server;

/**
 * Periodically ensure Jenkins and resources it manages in OpenStacks are not leaked.
 *
 * Currently it ensures:
 *
 * - Node pending deletion get terminated with their servers.
 * - Servers that are running longer than declared are terminated.
 * - Nodes with server missing are terminated.
 */
@Extension
@Restricted(NoExternalUse.class)
public final class JCloudsCleanupThread extends AsyncPeriodicWork {
    private static final Logger LOGGER = Logger.getLogger(JCloudsCleanupThread.class.getName());

    public JCloudsCleanupThread() {
        super("OpenStack slave cleanup");
    }

    @Override
    public long getRecurrencePeriod() {
        return recurrencePeriod(Functions.getIsUnitTest());
    }

    static long recurrencePeriod(boolean isUnitTest) {
        return isUnitTest ? Long.MAX_VALUE : TimeUnit.SECONDS.toMillis(10);
    }

    @Override
    public void execute(TaskListener listener) {
        long passStartedAt = System.currentTimeMillis();
        List<JCloudsCloud> dueClouds = getDueClouds(passStartedAt);
        Set<JCloudsCloud> dueCloudSet = Collections.newSetFromMap(new IdentityHashMap<>());
        dueCloudSet.addAll(dueClouds);
        Set<JCloudsCloud> failedClouds = Collections.newSetFromMap(new IdentityHashMap<>());

        try {
            terminateNodesPendingDeletion(dueCloudSet);

            @Nonnull
            HashMap<JCloudsCloud, List<Server>> runningServers = destroyServersOutOfScope(dueClouds, failedClouds);

            terminatesNodesWithoutServers(runningServers, dueCloudSet, failedClouds);

            cleanOrphanedFips(dueClouds, failedClouds);
        } catch (Throwable ex) {
            LOGGER.log(Level.SEVERE, "Unable to perform the cleanup", ex);
            failedClouds.addAll(dueClouds);
        } finally {
            long finishedAt = System.currentTimeMillis();
            for (JCloudsCloud cloud : dueClouds) {
                cloud.setLastCleanTime(failedClouds.contains(cloud) ? finishedAt : passStartedAt);
            }
        }
    }

    private static List<JCloudsCloud> getDueClouds(long nowMillis) {
        List<JCloudsCloud> dueClouds = new ArrayList<>();
        for (JCloudsCloud cloud : JCloudsCloud.getClouds()) {
            if ((nowMillis - cloud.getLastCleanTime()) >= cloud.getCleanfreqToMillis()) {
                dueClouds.add(cloud);
            }
        }
        return dueClouds;
    }

    private static @CheckForNull JCloudsCloud findCloud(@Nonnull String name) {
        Cloud cloud = Jenkins.get().clouds.getByName(name);
        return cloud instanceof JCloudsCloud ? (JCloudsCloud) cloud : null;
    }

    private static void recordCloudFailure(
            Set<JCloudsCloud> failedClouds, JCloudsCloud cloud, String action, Exception ex) {
        failedClouds.add(cloud);
        if (ex instanceof JCloudsCloud.LoginFailure) {
            LOGGER.log(
                    Level.WARNING,
                    "Unable to authenticate while attempting to " + action + " for cloud " + cloud.name + ": "
                            + ex.getMessage());
        } else {
            LOGGER.log(Level.SEVERE, "Unable to " + action + " for cloud " + cloud.name, ex);
        }
    }

    private void cleanOrphanedFips(List<JCloudsCloud> dueClouds, Set<JCloudsCloud> failedClouds) {
        for (JCloudsCloud cloud : dueClouds) {
            if (failedClouds.contains(cloud)) continue;

            try {
                Openstack openstack = cloud.getOpenstack();

                List<String> leaked = openstack.getFreeFipIds();
                if (leaked.isEmpty()) continue;

                LOGGER.info("Cleaning up floating IPs leaked from cloud " + cloud.name + ": " + leaked);

                for (String fip : leaked) {
                    try {
                        openstack.destroyFip(fip);
                    } catch (Exception ex) {
                        LOGGER.log(
                                Level.WARNING,
                                "Unable to release floating IP " + fip + " leaked from cloud " + cloud.name,
                                ex);
                    }
                }
            } catch (Exception ex) {
                recordCloudFailure(failedClouds, cloud, "clean orphaned floating IPs", ex);
            }
        }
    }

    private void terminateNodesPendingDeletion(Set<JCloudsCloud> dueClouds) {
        for (final JCloudsComputer comp : JCloudsComputer.getAll()) {
            JCloudsCloud cloud = findCloud(comp.getId().getCloudName());
            if (cloud != null && !dueClouds.contains(cloud)) continue;
            if (!comp.isIdle()) continue;

            final JCloudsSlave node = comp.getNode();
            if (node == null || !node.claimCleanupDeletion(comp)) continue;
            if (comp.isPendingDelete()) {
                LOGGER.log(
                        Level.INFO, "Deleting pending node " + comp.getName() + ". Reason: " + comp.getOfflineCause());
                deleteComputer(comp);
            } else {
                LOGGER.log(
                        Level.WARNING,
                        "Deleting broken node " + comp.getName() + " (" + getTerminalDiagnosis(comp) + "). Reason: "
                                + comp.getOfflineCause());

                deleteComputer(comp);
            }
        }
    }

    @Restricted(NoExternalUse.class)
    public static boolean isHeld(String cloudName, String serverId) {
        for (JCloudsComputer computer : JCloudsComputer.getAll()) {
            JCloudsSlave node = computer.getNode();
            if (node != null
                    && computer.getId().getCloudName().equals(cloudName)
                    && node.getServerId().equals(serverId)
                    && node.initializeAndCheckDisconnectGracePeriod(computer)) {
                return true;
            }
        }
        return false;
    }

    private String getTerminalDiagnosis(JCloudsComputer comp) {
        try {
            JCloudsSlave node = comp.getNode();
            if (node == null) return "Node is gone";

            JCloudsCloud cloud;
            try {
                cloud = JCloudsCloud.getByName(comp.getId().getCloudName());
            } catch (IllegalArgumentException e) {
                return "Cloud no longer configured - cannot get more info";
            }
            Server server;
            try {
                server = cloud.getOpenstack().getServerById(node.getServerId());
            } catch (NoSuchElementException e) {
                return "Server does not exist in OpenStack";
            }
            return server.toString();
            // TODO capturing server log might be useful
        } catch (Exception ex) {
            LOGGER.log(Level.WARNING, "Failed diagnosing computer failure", ex);
            return "none";
        }
    }

    private void deleteComputer(JCloudsComputer comp) {
        JCloudsSlave node = comp.getNode();
        try {
            comp.deleteSlave();
        } catch (Throwable e) {
            if (node != null) node.releaseCleanupDeletion();
            LOGGER.log(Level.WARNING, "Failed to disconnect and delete " + comp.getName(), e);
        }
    }

    private void deleteComputer(JCloudsComputer comp, CauseOfInterruption coi) {
        try {
            for (Executor e : comp.getExecutors()) {
                e.interrupt(Result.ABORTED, coi);
            }
            for (Executor e : comp.getOneOffExecutors()) {
                e.interrupt(Result.ABORTED, coi);
            }
            comp.deleteSlave();
        } catch (Throwable e) {
            LOGGER.log(Level.WARNING, "Failed to disconnect and delete " + comp.getName(), e);
        }
    }

    /**
     * @return Servers not destroyed as they are in scope.
     */
    private @Nonnull HashMap<JCloudsCloud, List<Server>> destroyServersOutOfScope(
            List<JCloudsCloud> dueClouds, Set<JCloudsCloud> failedClouds) {
        HashMap<JCloudsCloud, List<Server>> runningServers = new HashMap<>();
        for (JCloudsCloud jc : dueClouds) {
            try {
                List<Server> inScope = new ArrayList<>();
                List<Server> servers = jc.getOpenstack().getRunningNodes();
                for (Server server : servers) {
                    ServerScope scope = ServerScope.extract(server);
                    if (scope.isOutOfScope(server) && !isHeld(jc.name, server.getId())) {
                        LOGGER.info("Server " + server.getName() + " run out of its scope " + scope + ". Terminating: "
                                + server);
                        AsyncResourceDisposer.get().dispose(new DestroyMachine(jc.name, server.getId()));
                    } else {
                        inScope.add(server);
                    }
                }
                runningServers.put(jc, inScope);
            } catch (Exception ex) {
                recordCloudFailure(failedClouds, jc, "clean up servers", ex);
            }
        }

        return runningServers;
    }

    private void terminatesNodesWithoutServers(
            @Nonnull HashMap<JCloudsCloud, List<Server>> runningServers,
            Set<JCloudsCloud> dueClouds,
            Set<JCloudsCloud> failedClouds) {
        Map<String, JCloudsComputer> jenkinsComputers = new HashMap<>();
        for (JCloudsComputer computer : JCloudsComputer.getAll()) {
            String cloudName = computer.getId().getCloudName();
            JCloudsCloud cloud = findCloud(cloudName);
            if (cloud == null) {
                LOGGER.warning("The cloud " + cloudName + " does not longer exists for " + computer.getName());
                continue;
            }
            if (!dueClouds.contains(cloud) || failedClouds.contains(cloud)) continue;

            JCloudsSlave node = computer.getNode();
            if (node != null) {
                jenkinsComputers.put(node.getServerId(), computer);
            }
        }

        // Eliminate computers we have servers for
        for (Map.Entry<JCloudsCloud, List<Server>> e : runningServers.entrySet()) {
            for (Server server : e.getValue()) {
                jenkinsComputers.remove(server.getId());
            }
        }

        for (Map.Entry<String, JCloudsComputer> entry : jenkinsComputers.entrySet()) {
            JCloudsComputer computer = entry.getValue();
            String id = entry.getKey();
            String cloudName = computer.getId().getCloudName();
            JCloudsCloud cloud = findCloud(cloudName);
            if (cloud == null) {
                LOGGER.warning("The cloud " + cloudName + " does not longer exists for " + computer.getName());
                // TODO: we ware unable to perform the double lookup - keeping the node alive. Once we are confident
                // enough in this, we can do the cleanup anyway
                continue;
            }

            try { // Double check server does not exist before interrupting jobs
                Server explicitLookup = cloud.getOpenstack().getServerById(id);
                if (isHeld(cloudName, id)) continue;
                if (Openstack.isOccupied(explicitLookup)) {
                    LOGGER.severe(getClass().getSimpleName() + " incorrectly detected orphaned computer for "
                            + explicitLookup);
                    continue; // Do not kill it
                }
            } catch (NoSuchElementException expected) {
                // Gone as expected
            } catch (Exception ex) {
                recordCloudFailure(
                        failedClouds, cloud, "verify OpenStack server " + id + " for " + computer.getName(), ex);
                continue;
            }

            String msg = "OpenStack server (" + id + ") is not running for computer " + computer.getName()
                    + ". Terminating!";
            LOGGER.warning(msg);
            deleteComputer(computer, new MessageInterruption(msg));
        }
    }

    @Override
    protected Level getNormalLoggingLevel() {
        return Level.OFF;
    }

    @Override
    protected Level getSlowLoggingLevel() {
        return Level.INFO;
    }

    private static class MessageInterruption extends CauseOfInterruption {
        private static final long serialVersionUID = 7125610351278586647L;

        private final String msg;

        private MessageInterruption(String msg) {
            this.msg = msg;
        }

        @Override
        public String getShortDescription() {
            return msg;
        }
    }
}
