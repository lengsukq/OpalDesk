package io.github.lengsukq.opaldesk.daemon.platform;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AppOrientationCompatHelperTest {

    @Test
    public void gatesOnAndroid14AndExcludesSystemAndBlockedPackages() {
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(33, "com.example.piliplus"));
        assertTrue(AppOrientationCompatHelper.shouldApplyForPackage(34, "com.example.piliplus"));
        assertTrue(AppOrientationCompatHelper.shouldApplyForPackage(37, "com.tencent.mm"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "com.android.settings"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "com.android.systemui"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "android"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "io.github.lengsukq.opaldesk"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "bad;pkg"));
    }

    @Test
    public void buildsExpectedChangeIdsForApi34AndApi36() {
        String[] cmd34 = AppOrientationCompatHelper.buildApplyCommand(34, "com.example.piliplus");
        assertEquals("sh", cmd34[0]);
        assertEquals("-c", cmd34[1]);
        assertTrue(cmd34[2].contains("enable --no-kill 310816437"));
        assertTrue(cmd34[2].contains("enable --no-kill 254631730"));
        assertTrue(cmd34[2].contains("disable --no-kill 265452344"));
        assertFalse(cmd34[2].contains("357141415"));
        assertEquals("com.example.piliplus", cmd34[4]);

        String[] cmd36 = AppOrientationCompatHelper.buildApplyCommand(36, "com.example.piliplus");
        assertTrue(cmd36[2].contains("enable --no-kill 357141415"));
    }

    @Test
    public void appliesOncePerPackageAndResetsOnShutdown() {
        List<String[]> calls = new ArrayList<>();
        AppOrientationCompatHelper helper = new AppOrientationCompatHelper(argv -> {
            calls.add(argv);
            return true;
        });

        assertTrue(helper.ensureApplied(37, "com.example.piliplus"));
        assertTrue(helper.ensureApplied(37, "com.example.piliplus"));
        assertEquals(1, calls.size());

        helper.resetAllApplied(37);
        assertEquals(2, calls.size());
        assertTrue(calls.get(1)[2].contains("reset --no-kill 310816437"));
        assertTrue(calls.get(1)[2].contains("reset --no-kill 357141415"));

        // After reset, applying again should re-run cleanly.
        assertTrue(helper.ensureApplied(37, "com.example.piliplus"));
        assertEquals(3, calls.size());
    }

    @Test
    public void persistsAppliedPackagesAndRecoversFromPreviousCrash() throws Exception {
        java.io.File tmpDir = java.nio.file.Files.createTempDirectory("opal_compat_backup_test").toFile();
        java.io.File backup = new java.io.File(tmpDir, "opaldesk_compat_backup.conf");
        List<String[]> session1Calls = new ArrayList<>();
        AppOrientationCompatHelper crashedSession = new AppOrientationCompatHelper(argv -> {
            session1Calls.add(argv);
            return true;
        }, backup);

        assertTrue(crashedSession.ensureApplied(36, "com.example.piliplus"));
        assertTrue(crashedSession.ensureApplied(36, "com.tencent.mm"));
        assertTrue("Write-ahead backup must exist after applying compat overrides", backup.isFile());

        // Simulate daemon crash without resetAllApplied(): new helper recovers both packages
        List<String[]> recoveryCalls = new ArrayList<>();
        AppOrientationCompatHelper recoveredSession = new AppOrientationCompatHelper(argv -> {
            recoveryCalls.add(argv);
            return true;
        }, backup);

        assertEquals(2, recoveredSession.recoverFromPreviousCrashIfNeeded(36));
        assertEquals(2, recoveryCalls.size());
        assertTrue(recoveryCalls.get(0)[2].contains("reset --no-kill 310816437"));
        assertTrue(recoveryCalls.get(1)[2].contains("reset --no-kill 357141415"));
        assertFalse("Backup file must be removed after crash recovery", backup.exists());

        // Clean shutdown path also deletes backup file
        assertTrue(recoveredSession.ensureApplied(36, "com.example.piliplus"));
        assertTrue(backup.isFile());
        recoveredSession.resetAllApplied(36);
        assertFalse(backup.exists());
    }

    @Test
    public void reconcileActivePackagesResetsClosedAppsAndPreservesStandaloneAndLocalApps() throws Exception {
        java.io.File dir = java.nio.file.Files.createTempDirectory("opaldesk_compat_reconcile_").toFile();
        java.io.File backup = new java.io.File(dir, "compat_reconcile.conf");
        try {
            java.util.List<String> resetPkgs = new java.util.ArrayList<>();
            AppOrientationCompatHelper helper = new AppOrientationCompatHelper(argv -> {
                if (argv.length >= 5 && argv[2].contains("reset --no-kill")) {
                    resetPkgs.add(argv[4]);
                }
                return true;
            }, backup);

            assertTrue(helper.ensureApplied(36, "com.example.local"));
            assertTrue(helper.ensureApplied(36, "com.example.standalone"));
            assertTrue(helper.ensureApplied(36, "com.example.closed"));

            // Keep local + standalone active; only com.example.closed should be reset
            java.util.Set<String> active = new java.util.HashSet<>(
                    java.util.Arrays.asList("com.example.local", "com.example.standalone"));
            assertEquals(1, helper.reconcileActivePackages(36, active));
            assertEquals(java.util.Collections.singletonList("com.example.closed"), resetPkgs);
            assertTrue("Backup must remain while active packages still hold compat overrides", backup.isFile());

            // When both local and standalone close, remaining overrides reset and backup file is deleted
            resetPkgs.clear();
            assertEquals(2, helper.reconcileActivePackages(36, java.util.Collections.emptySet()));
            assertEquals(2, resetPkgs.size());
            assertTrue(resetPkgs.contains("com.example.local"));
            assertTrue(resetPkgs.contains("com.example.standalone"));
            assertFalse("Backup must be deleted once all active packages are gone", backup.exists());
        } finally {
            backup.delete();
            dir.delete();
        }
    }
}
