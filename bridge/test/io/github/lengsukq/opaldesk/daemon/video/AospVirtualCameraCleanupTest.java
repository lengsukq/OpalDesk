package io.github.lengsukq.opaldesk.daemon.video;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AospVirtualCameraCleanupTest {

    @Test
    public void cleansUpStaleCompanionAssociationWhenPresentAndSkipsWhenAbsent() {
        List<String> cmds = new ArrayList<>();
        boolean cleaned = VirtualCameraPolicy.cleanupStaleCompanionAssociation(argv -> {
            String joined = String.join(" ", argv);
            cmds.add(joined);
            if ("cmd companiondevice list 0".equals(joined)) {
                return "id=42 package=com.android.shell mac=02:4f:50:41:4c:01\n";
            }
            return "";
        });
        assertTrue(cleaned);
        assertTrue(cmds.contains("cmd companiondevice disassociate 0 com.android.shell 02:4f:50:41:4c:01"));

        cmds.clear();
        boolean skipped = VirtualCameraPolicy.cleanupStaleCompanionAssociation(argv -> {
            String joined = String.join(" ", argv);
            cmds.add(joined);
            return "";
        });
        assertFalse(skipped);
        assertFalse(cmds.contains("cmd companiondevice disassociate 0 com.android.shell 02:4f:50:41:4c:01"));
    }
}
