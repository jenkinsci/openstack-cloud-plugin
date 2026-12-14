package jenkins.plugins.openstack.compute;

import static hudson.util.FormValidation.Kind.ERROR;
import static hudson.util.FormValidation.Kind.OK;
import static hudson.util.FormValidation.Kind.WARNING;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyBoolean;
import static org.mockito.Matchers.anyLong;
import static org.mockito.Matchers.anyString;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import hudson.util.ComboBoxModel;
import hudson.util.FormValidation;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Callable;
import jenkins.plugins.openstack.PluginTestRule;
import jenkins.plugins.openstack.compute.auth.OpenstackCredential;
import jenkins.plugins.openstack.compute.auth.OpenstackCredentials;
import jenkins.plugins.openstack.compute.internal.Openstack;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.openstack4j.api.exceptions.AuthenticationException;
import org.openstack4j.model.compute.Flavor;
import org.openstack4j.model.compute.ext.AvailabilityZone;

/**
 * @author ogondza.
 */
public class SlaveOptionsDescriptorTest {

    public @Rule PluginTestRule j = new PluginTestRule();

    private SlaveOptionsDescriptor d;

    @Before
    public void before() {
        d = (SlaveOptionsDescriptor) j.jenkins.getDescriptorOrDie(SlaveOptions.class);
    }

    @Test
    public void doCheckInstanceCap() {
        assertThat(d.doCheckInstanceCap(null, null), j.validateAs(OK, "Inherited value: 10"));
        assertThat(d.doCheckInstanceCap(null, "3"), j.validateAs(OK, "Inherited value: 3"));
        assertThat(
                d.doCheckInstanceCap(null, "err"),
                j.validateAs(OK, "Inherited value: err")); // It is ok, error should be reported for the default
        assertThat(d.doCheckInstanceCap("1", "1"), j.validateAs(OK, null)); // TODO do we want to report def == value ?
        // assertEquals(OK, d.doCheckInstanceCap("0", "1").kind); TODO this can be a handy way to disable the
        // cloud/template temporarily

        assertThat(d.doCheckInstanceCap("err", null), j.validateAs(ERROR, "Not a number"));
        assertThat(d.doCheckInstanceCap("err", "1"), j.validateAs(ERROR, "Not a number"));
        assertThat(d.doCheckInstanceCap("-1", null), j.validateAs(ERROR, "Not a positive number"));
        assertThat(d.doCheckInstanceCap("-1", "1"), j.validateAs(ERROR, "Not a positive number"));
    }

    @Test
    public void doCheckStartTimeout() {
        assertThat(d.doCheckStartTimeout(null, null), j.validateAs(OK, "Inherited value: 600000"));
        assertThat(d.doCheckStartTimeout(null, "10"), j.validateAs(OK, "Inherited value: 10"));
        assertThat(
                d.doCheckStartTimeout(null, "err"),
                j.validateAs(OK, "Inherited value: err")); // It is ok, error should be reported for the default
        assertThat(d.doCheckStartTimeout("1", "1"), j.validateAs(OK, null)); // "Inherited value: 1"

        assertThat(d.doCheckStartTimeout("0", "1"), j.validateAs(ERROR, "Not a positive number"));
        assertThat(d.doCheckStartTimeout("err", null), j.validateAs(ERROR, "Not a number"));
        assertThat(d.doCheckStartTimeout("err", "1"), j.validateAs(ERROR, "Not a number"));
        assertThat(d.doCheckStartTimeout("-1", null), j.validateAs(ERROR, "Not a positive number"));
        assertThat(d.doCheckStartTimeout("-1", "1"), j.validateAs(ERROR, "Not a positive number"));
    }

    @Test
    public void doCheckNumExecutors() {
        assertThat(d.doCheckNumExecutors(null, null), j.validateAs(OK, "Inherited value: 1"));
        assertThat(d.doCheckNumExecutors(null, "10"), j.validateAs(OK, "Inherited value: 10"));
        assertThat(
                d.doCheckNumExecutors(null, "err"),
                j.validateAs(OK, "Inherited value: err")); // It is ok, error should be reported for the default
        assertThat(d.doCheckNumExecutors("1", "1"), j.validateAs(OK, null)); // "Inherited value: 1"

        assertThat(d.doCheckNumExecutors("0", "1"), j.validateAs(ERROR, "Not a positive number"));
        assertThat(d.doCheckNumExecutors("err", null), j.validateAs(ERROR, "Not a number"));
        assertThat(d.doCheckNumExecutors("err", "1"), j.validateAs(ERROR, "Not a number"));
        assertThat(d.doCheckNumExecutors("-1", null), j.validateAs(ERROR, "Not a positive number"));
        assertThat(d.doCheckNumExecutors("-1", "1"), j.validateAs(ERROR, "Not a positive number"));
    }

    @Test
    public void doCheckRetentionTime() {
        assertThat(d.doCheckRetentionTime(null, null), j.validateAs(OK, "Inherited value: 30"));
        assertThat(d.doCheckRetentionTime(null, "10"), j.validateAs(OK, "Inherited value: 10"));
        assertThat(
                d.doCheckRetentionTime(null, "err"),
                j.validateAs(OK, "Inherited value: err")); // It is ok, error should be reported for the default
        assertThat(d.doCheckRetentionTime("1", "1"), j.validateAs(OK, null)); // "Inherited value: 1"
        assertThat(d.doCheckRetentionTime("0", "1"), j.validateAs(OK, null));
        assertThat(d.doCheckRetentionTime("-1", null), j.validateAs(OK, "Keep forever"));
        assertThat(d.doCheckRetentionTime("-1", "1"), j.validateAs(OK, "Keep forever"));

        assertThat(d.doCheckRetentionTime("err", null), j.validateAs(ERROR, "Not a number"));
        assertThat(d.doCheckRetentionTime("err", "1"), j.validateAs(ERROR, "Not a number"));
    }

    @Test
    public void doFillAvailabilityZoneItemsGivenAZsThenPopulatesList() {
        final AvailabilityZone az1 = mock(AvailabilityZone.class, "az1");
        final AvailabilityZone az2 = mock(AvailabilityZone.class, "az2");
        final String openstackAuth = j.dummyCredentials();
        when(az1.getZoneName()).thenReturn("az1Name");
        when(az2.getZoneName()).thenReturn("az2Name");
        final List<AvailabilityZone> azs = Arrays.asList(az1, az2);
        final Openstack os = j.fakeOpenstackFactory();
        doReturn(azs).when(os).getAvailabilityZones();

        final ComboBoxModel actual =
                d.doFillAvailabilityZoneItems("az2Name", "OSurl", false, openstackAuth, "OSzone", 10000);

        assertEquals(2, actual.size());
        final String az1Option = actual.get(0);
        assertThat(az1Option, equalTo("az1Name"));
        final String az2Option = actual.get(1);
        assertThat(az2Option, equalTo("az2Name"));
    }

    @Test
    public void doFillAvailabilityZoneItemsGivenNoSupportForAZsThenGivesEmptyList() {
        final Openstack os = j.fakeOpenstackFactory();
        final String openstackAuth = j.dummyCredentials();
        doThrow(new RuntimeException("OpenStack said no")).when(os).getAvailabilityZones();

        final ComboBoxModel actual =
                d.doFillAvailabilityZoneItems("az2Name", "OSurl", false, openstackAuth, "OSzone", 10000);

        assertEquals(0, actual.size());
    }

    @Test
    public void doCheckAvailabilityZoneGivenAZThenReturnsOK() {
        final Openstack os = j.fakeOpenstackFactory();
        final String openstackAuth = j.dummyCredentials();

        final FormValidation actual = d.doCheckAvailabilityZone(
                "chosenAZ",
                "",
                "OSurl",
                false,
                "OSurl",
                openstackAuth,
                openstackAuth,
                "OSzone",
                "OSzone",
                10000,
                10000);

        assertThat(actual, j.validateAs(FormValidation.ok()));
        verifyNoMoreInteractions(os);
    }

    @Test
    public void doCheckAvailabilityZoneGivenDefaultAZThenReturnsOKWithDefault() {
        final String value = "";
        final String def = "defaultAZ";
        final Openstack os = j.fakeOpenstackFactory();
        final String openstackAuth = j.dummyCredentials();

        final FormValidation actual = d.doCheckAvailabilityZone(
                value, def, "OSurl", false, "OSurl", openstackAuth, openstackAuth, "OSzone", "OSzone", 10000, 10000);

        assertThat(actual, j.validateAs(OK, "Inherited value: " + def));
        verifyNoMoreInteractions(os);
    }

    @Test
    public void doCheckAvailabilityZoneGivenNoAZAndOnlyOneZoneToChooseFromThenReturnsOK() {
        final AvailabilityZone az1 = mock(AvailabilityZone.class, "az1");
        when(az1.getZoneName()).thenReturn("az1Name");
        final List<AvailabilityZone> azs = Collections.singletonList(az1);
        final Openstack os = j.fakeOpenstackFactory();
        doReturn(azs).when(os).getAvailabilityZones();
        final String openstackAuth = j.dummyCredentials();

        final FormValidation actual = d.doCheckAvailabilityZone(
                "", "", "OSurl", false, "OSurl", openstackAuth, openstackAuth, "OSzone", "OSzone", 10000, 10000);

        assertThat(actual, j.validateAs(FormValidation.ok()));
    }

    @Test
    public void doCheckAvailabilityZoneGivenNoAZAndNoSupportForAZsThenReturnsOK() {
        final Openstack os = j.fakeOpenstackFactory();
        doThrow(new RuntimeException("OpenStack said no")).when(os).getAvailabilityZones();
        final String value = "";
        final String def = "";
        final String openstackAuth = j.dummyCredentials();

        final FormValidation actual = d.doCheckAvailabilityZone(
                value, def, "OSurl", false, "OSurl", openstackAuth, openstackAuth, "OSzone", "OSzone", 10000, 10000);

        assertThat(actual, j.validateAs(FormValidation.ok()));
    }

    @Test
    public void doCheckAvailabilityZoneGivenNoAZAndMultipleZoneToChooseFromThenReturnsWarning() {
        final AvailabilityZone az1 = mock(AvailabilityZone.class, "az1");
        final AvailabilityZone az2 = mock(AvailabilityZone.class, "az2");
        when(az1.getZoneName()).thenReturn("az1Name");
        when(az2.getZoneName()).thenReturn("az2Name");
        final List<AvailabilityZone> azs = Arrays.asList(az1, az2);
        final Openstack os = j.fakeOpenstackFactory();
        doReturn(azs).when(os).getAvailabilityZones();
        final String value = "";
        final String def = "";
        final String openstackAuth = j.dummyCredentials();
        final FormValidation actual = d.doCheckAvailabilityZone(
                value, def, "OSurl", false, "OSurl", openstackAuth, openstackAuth, "OSzone", "OSzone", 10000, 10000);

        assertThat(actual, j.validateAs(FormValidation.warning("Ambiguity warning: Multiple zones found.")));
    }

    @Test
    public void doCheckHardwareIdWarnsWhenFlavorIsNoLongerOffered() {
        final Flavor flavor = mock(Flavor.class);
        when(flavor.getId()).thenReturn("offered-flavor");
        final Openstack os = j.fakeOpenstackFactory();
        doReturn(Collections.singletonList(flavor)).when(os).getSortedFlavors();
        final String auth = j.dummyCredentials();

        assertThat(
                d.doCheckHardwareId(
                        "removed-flavor",
                        "",
                        "OSurl",
                        false,
                        false,
                        "OSurl",
                        auth,
                        auth,
                        "OSzone",
                        "OSzone",
                        10000,
                        10000),
                j.validateAs(
                        WARNING,
                        "Hardware removed-flavor is not offered by OpenStack, so provisioning will likely fail"));
        assertThat(
                d.doCheckHardwareId(
                        "offered-flavor",
                        "",
                        "OSurl",
                        false,
                        false,
                        "OSurl",
                        auth,
                        auth,
                        "OSzone",
                        "OSzone",
                        10000,
                        10000),
                j.validateAs(OK, null));
        assertThat(
                d.doCheckHardwareId(
                        null, null, "OSurl", false, false, "OSurl", auth, auth, "OSzone", "OSzone", 10000, 10000),
                j.validateAs(ERROR, "Required"));
    }

    @Test
    public void doCheckFloatingIpPoolWarnsWhenPoolIsNoLongerOffered() {
        final Openstack os = j.fakeOpenstackFactory();
        doReturn(Collections.singletonList("offered-pool")).when(os).getSortedIpPools();
        final String auth = j.dummyCredentials();

        assertThat(
                d.doCheckFloatingIpPool(
                        "removed-pool",
                        "",
                        "OSurl",
                        false,
                        false,
                        "OSurl",
                        auth,
                        auth,
                        "OSzone",
                        "OSzone",
                        10000,
                        10000),
                j.validateAs(
                        WARNING,
                        "Floating IP pool removed-pool is not offered by OpenStack, so provisioning will likely fail"));
        assertThat(
                d.doCheckFloatingIpPool(
                        "offered-pool",
                        "",
                        "OSurl",
                        false,
                        false,
                        "OSurl",
                        auth,
                        auth,
                        "OSzone",
                        "OSzone",
                        10000,
                        10000),
                j.validateAs(OK, null));
        assertThat(
                d.doCheckFloatingIpPool(
                        "", "", "OSurl", false, false, "OSurl", auth, auth, "OSzone", "OSzone", 10000, 10000),
                j.validateAs(OK, null));
    }

    @Test
    public void doCheckKeyPairNameWarnsWhenKeyPairIsNoLongerOffered() {
        final Openstack os = j.fakeOpenstackFactory();
        doReturn(Collections.singletonList("offered-key")).when(os).getSortedKeyPairNames();
        final String auth = j.dummyCredentials();

        assertThat(
                d.doCheckKeyPairName(
                        "removed-key",
                        "",
                        "OSurl",
                        false,
                        false,
                        "OSurl",
                        auth,
                        auth,
                        "OSzone",
                        "OSzone",
                        10000,
                        10000),
                j.validateAs(
                        WARNING, "Key pair removed-key is not offered by OpenStack, so provisioning will likely fail"));
        assertThat(
                d.doCheckKeyPairName(
                        "offered-key",
                        "",
                        "OSurl",
                        false,
                        false,
                        "OSurl",
                        auth,
                        auth,
                        "OSzone",
                        "OSzone",
                        10000,
                        10000),
                j.validateAs(OK, null));
    }

    @Test
    public void doCheckHardwareIdWarnsWhenInheritedFlavorIsNoLongerOffered() {
        final Flavor flavor = mock(Flavor.class);
        when(flavor.getId()).thenReturn("offered-flavor");
        final Openstack os = j.fakeOpenstackFactory();
        doReturn(Collections.singletonList(flavor)).when(os).getSortedFlavors();
        final String auth = j.dummyCredentials();

        // the template leaves the field blank and inherits the cloud's value
        assertThat(
                d.doCheckHardwareId(
                        "", "removed-flavor", null, false, false, "OSurl", null, auth, null, "OSzone", 0, 10000),
                j.validateAs(
                        WARNING,
                        "Hardware removed-flavor is not offered by OpenStack, so provisioning will likely fail"));
        assertThat(
                d.doCheckHardwareId(
                        "", "offered-flavor", null, false, false, "OSurl", null, auth, null, "OSzone", 0, 10000),
                j.validateAs(OK, "Inherited value: offered-flavor"));
    }

    @Test
    public void doCheckDropdownsDoNotWarnWhenOpenstackCannotBeQueried() {
        final String auth = j.dummyCredentials();
        final Openstack os = j.fakeOpenstackFactory();
        doThrow(new AuthenticationException("Not this time", 401)).when(os).getSortedFlavors();
        doThrow(new AuthenticationException("Not this time", 401)).when(os).getSortedIpPools();
        doThrow(new AuthenticationException("Not this time", 401)).when(os).getSortedKeyPairNames();

        assertThat(
                d.doCheckHardwareId(
                        "any", "", "OSurl", false, false, "OSurl", auth, auth, "OSzone", "OSzone", 10000, 10000),
                j.validateAs(OK, null));
        assertThat(
                d.doCheckFloatingIpPool(
                        "any", "", "OSurl", false, false, "OSurl", auth, auth, "OSzone", "OSzone", 10000, 10000),
                j.validateAs(OK, null));
        assertThat(
                d.doCheckKeyPairName(
                        "any", "", "OSurl", false, false, "OSurl", auth, auth, "OSzone", "OSzone", 10000, 10000),
                j.validateAs(OK, null));
        // Without authentication details there is nothing to ask
        assertThat(
                d.doCheckHardwareId("any", "", null, false, false, null, null, null, null, null, 0, 0),
                j.validateAs(OK, null));
    }

    @Test
    public void doCheckDropdownsUseIgnoreSslFromTheCloudOfATemplate() throws Exception {
        final String auth = j.dummyCredentials();
        final Openstack os = mock(Openstack.class);
        doReturn(Collections.emptyList()).when(os).getSortedKeyPairNames();
        final Openstack.FactoryEP factory = j.mockOpenstackFactory();
        when(factory.getOpenstack(anyString(), anyBoolean(), any(OpenstackCredential.class), anyString(), anyLong()))
                .thenReturn(os);

        // the template's options only see the cloud's ignoreSsl two levels up
        assertThat(
                d.doCheckKeyPairName(
                        "removed-key", "", null, false, true, "OSurl", null, auth, null, "OSzone", 0, 10000),
                j.validateAs(
                        WARNING, "Key pair removed-key is not offered by OpenStack, so provisioning will likely fail"));
        verify(factory).getOpenstack(eq("OSurl"), eq(true), any(OpenstackCredential.class), eq("OSzone"), eq(10000L));
    }

    @Test
    public void fillDependencies() throws Exception {
        List<String> expected = Arrays.asList(
                "../endPointUrl", "../../endPointUrl",
                "../ignoreSsl", "../../ignoreSsl",
                "../credentialsId", "../../credentialsId",
                "../zone", "../../zone",
                "../cleanfreq", "../../cleanfreq");

        assertThat(getFillDependencies("keyPairName"), equalTo(expected));
        assertThat(getFillDependencies("floatingIpPool"), equalTo(expected));
        assertThat(getFillDependencies("hardwareId"), equalTo(expected));

        assertFillWorks("floatingIpPool");
        assertFillWorks("hardwareId");
        assertFillWorks("keyPairName");
    }

    private void assertFillWorks(String attribute) throws Exception {
        final String END_POINT = "END_POINT-" + attribute;
        final Boolean IGNORE_SSL = false;
        final String CREDENTIALSID = j.dummyCredentials();
        final String REGION = "REGION";
        final long CLEANFREQ = 10000;
        final String QUERY_STRING = String.format(
                "?endPointUrl=%s&ignoreSsl=%s&credentialsId=%s&zone=%s&cleanfreq=%s",
                END_POINT, IGNORE_SSL, CREDENTIALSID, REGION, CLEANFREQ);

        String contextPath = j.getURL().getFile();
        String fillUrl = getFillUrl(attribute);
        assertThat(fillUrl, startsWith(contextPath));
        fillUrl = fillUrl.substring(contextPath.length());

        Openstack.FactoryEP factory = j.mockOpenstackFactory();
        when(factory.getOpenstack(anyString(), anyBoolean(), any(OpenstackCredential.class), anyString(), anyLong()))
                .thenThrow(new AuthenticationException(
                        "No one cares as we are testing if correct credentials are passed in", 42));

        URL url = new URL(j.getURL().toExternalForm() + fillUrl + QUERY_STRING);
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getPage(wc.addCrumb(new WebRequest(url, HttpMethod.POST)));

        verify(factory)
                .getOpenstack(
                        eq(END_POINT),
                        eq(IGNORE_SSL),
                        eq(OpenstackCredentials.getCredential(CREDENTIALSID)),
                        eq(REGION),
                        eq(CLEANFREQ));
        verifyNoMoreInteractions(factory);
    }

    private List<String> getFillDependencies(final String field) throws Exception {
        final HashMap<String, Object> map = getFillData(field);

        List<String> out = new ArrayList<>(Arrays.asList(((String) map.get("fillDependsOn")).split(" ")));
        assertTrue(out.contains(field));
        out.remove(field);
        return out;
    }

    private String getFillUrl(final String field) throws Exception {
        final HashMap<String, Object> map = getFillData(field);

        return (String) map.get("fillUrl");
    }

    private HashMap<String, Object> getFillData(final String field) throws Exception {
        final HashMap<String, Object> map = new HashMap<>();
        // StaplerRequest required
        j.executeOnServer(new Callable<Void>() {
            @Override
            public Void call() {
                SlaveOptionsDescriptor d = (SlaveOptionsDescriptor) j.jenkins.getDescriptorOrDie(SlaveOptions.class);
                d.calcFillSettings(field, map);
                return null;
            }
        });
        return map;
    }
}
