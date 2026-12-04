package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VirtualDisplayStatusBarInsetTest {
    @Test
    public void disablesInsetAttachmentForUnknownPidAndAndroid14ShellSecurityException() {
        assertTrue(DisplayGeometryUtil.shouldDisableStatusBarInsetOnError(
                new IllegalStateException("Unknown pid=2840 uid=2000")));
        assertTrue(DisplayGeometryUtil.shouldDisableStatusBarInsetOnError(
                new SecurityException("Failed to find PID 22184")));
    }

    @Test
    public void keepsInsetAttachmentEnabledForUnrelatedOrNullErrors() {
        assertFalse(DisplayGeometryUtil.shouldDisableStatusBarInsetOnError(null));
        assertFalse(DisplayGeometryUtil.shouldDisableStatusBarInsetOnError(
                new IllegalStateException("ApplicationSharedMemory not initialized")));
        assertFalse(DisplayGeometryUtil.shouldDisableStatusBarInsetOnError(
                new SecurityException("Permission denied")));
        assertFalse(DisplayGeometryUtil.shouldDisableStatusBarInsetOnError(
                new RuntimeException((String) null)));
    }
}
