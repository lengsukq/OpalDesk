package io.github.lengsukq.opaldesk.daemon.platform;

import org.junit.Test;
import java.io.File;
import java.nio.file.Files;
import java.util.LinkedHashSet;
import java.util.Set;
import static org.junit.Assert.*;

public class HostMediaDevicePolicyTest {
    private static final HostMediaDevicePolicy.Device HDMI = new HostMediaDevicePolicy.Device(9, "hdmi:1");
    private static final HostMediaDevicePolicy.Device HDMI2 = new HostMediaDevicePolicy.Device(10, "arc:2");
    private static final HostMediaDevicePolicy.Device BLUETOOTH = new HostMediaDevicePolicy.Device(8, "bt");
    private static final HostMediaDevicePolicy.Device WIRED = new HostMediaDevicePolicy.Device(3, "");
    private static final class Backend implements HostMediaDevicePolicy.Backend {
        final Set<HostMediaDevicePolicy.Device> outputs = new LinkedHashSet<>();
        final Set<HostMediaDevicePolicy.Device> excluded = new LinkedHashSet<>();
        boolean denyExclude;
        boolean denyRestore;
        int excludeCalls;
        @Override public Set<HostMediaDevicePolicy.Device> displayOutputs() { return new LinkedHashSet<>(outputs); }
        @Override public Set<HostMediaDevicePolicy.Device> nonDefaultOutputs() { return new LinkedHashSet<>(excluded); }
        @Override public boolean exclude(HostMediaDevicePolicy.Device d) {
            excludeCalls++;
            return !denyExclude && excluded.add(d);
        }
        @Override public boolean restore(HostMediaDevicePolicy.Device d) {
            return !denyRestore && excluded.remove(d);
        }
    }

    private File journal() throws Exception {
        return new File(Files.createTempDirectory("opal_hdmi_route").toFile(), "audio.hdmi");
    }

    @Test public void onlyHdmiChangesAndExistingRulesSurvive() throws Exception {
        Backend backend = new Backend();
        backend.outputs.addAll(Set.of(HDMI, HDMI2, BLUETOOTH, WIRED));
        backend.excluded.add(HDMI2);
        HostMediaDevicePolicy policy = new HostMediaDevicePolicy(backend);
        policy.setJournal(journal());
        assertTrue(policy.setEnabled(true));
        assertEquals(Set.of(HDMI, HDMI2), backend.excluded);
        assertEquals(1, backend.excludeCalls);
        assertTrue(policy.reapplyIfEnabled());
        assertEquals(1, backend.excludeCalls);
        assertTrue(policy.setEnabled(false));
        assertEquals(Set.of(HDMI2), backend.excluded);
    }

    @Test public void crashRecoveryRetainsFailedRestoreAndRetries() throws Exception {
        Backend backend = new Backend();
        backend.outputs.add(HDMI);
        File journal = journal();
        HostMediaDevicePolicy first = new HostMediaDevicePolicy(backend);
        first.setJournal(journal);
        assertTrue(first.setEnabled(true));
        HostMediaDevicePolicy restarted = new HostMediaDevicePolicy(backend);
        restarted.setJournal(journal);
        backend.denyRestore = true;
        assertFalse(restarted.recover());
        assertTrue(journal.length() > 0);
        backend.denyRestore = false;
        assertTrue(restarted.recover());
        assertTrue(backend.excluded.isEmpty());
        assertEquals(0, journal.length());
    }

    @Test public void deniedPolicyNeverChangesHeadsetsAndCanRetry() throws Exception {
        Backend backend = new Backend();
        backend.outputs.addAll(Set.of(HDMI, BLUETOOTH, WIRED));
        backend.denyExclude = true;
        HostMediaDevicePolicy policy = new HostMediaDevicePolicy(backend);
        policy.setJournal(journal());
        assertFalse(policy.setEnabled(true));
        assertTrue(backend.excluded.isEmpty());
        backend.denyExclude = false;
        assertTrue(policy.reapplyIfEnabled());
        assertEquals(Set.of(HDMI), backend.excluded);
    }
}
