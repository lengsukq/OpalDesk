package io.github.lengsukq.opaldesk.daemon.platform;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ConnectedDisplayEnablerPolicyTest {

    @Test
    public void parsesDisabledExternalDisplayFromAndroid15To17CmdOutput() {
        String output = ""
                + "Displays:\n"
                + "Display id 0: DisplayInfo{\"Built-in Screen\", displayId 0, type INTERNAL, state ON, isEnabled true}\n"
                + "Display id 8: DisplayInfo{\"HDMI Screen\", displayId 8, type EXTERNAL, state OFF, isEnabled false}\n"
                + "Display id 12: DisplayInfo{\"OpalWin-1\", displayId 12, type VIRTUAL, state ON, isEnabled false}\n"
                + "Display id 15: DisplayInfo{\"Living Room TV\", displayId 15, type WIFI, state OFF, isEnabled false}\n";

        Set<Integer> enabled = new HashSet<>(Collections.singletonList(0));
        List<Integer> ids = ConnectedDisplayEnablerPolicy
                .parseDisabledExternalDisplayIdsFromCmdOutput(output, enabled);
        assertEquals(Collections.singletonList(8), ids);
    }

    @Test
    public void skipsAlreadyEnabledExternalDisplayUnlessExplicitlyDisabled() {
        String output = ""
                + "Display id 5: DisplayInfo{\"DELL U2723QE\", displayId 5, type EXTERNAL, state ON, isEnabled true}\n"
                + "Display id 9: DisplayInfo{\"Portable Monitor\", displayId 9, type EXTERNAL, state OFF}\n";

        Set<Integer> enabled = new HashSet<>(Arrays.asList(0, 5));
        List<Integer> ids = ConnectedDisplayEnablerPolicy
                .parseDisabledExternalDisplayIdsFromCmdOutput(output, enabled);
        assertEquals(Collections.singletonList(9), ids);
    }

    @Test
    public void filtersCandidateExternalDisplaysSafely() {
        assertTrue(ConnectedDisplayEnablerPolicy.isCandidateDisabledExternalDisplay(
                8, "HDMI Screen", ConnectedDisplayEnablerPolicy.TYPE_EXTERNAL, false));
        assertFalse(ConnectedDisplayEnablerPolicy.isCandidateDisabledExternalDisplay(
                0, "Built-in Screen", ConnectedDisplayEnablerPolicy.TYPE_INTERNAL, false));
        assertFalse(ConnectedDisplayEnablerPolicy.isCandidateDisabledExternalDisplay(
                8, "HDMI Screen", ConnectedDisplayEnablerPolicy.TYPE_EXTERNAL, true));
        assertFalse(ConnectedDisplayEnablerPolicy.isCandidateDisabledExternalDisplay(
                10, "OpalWin-1", ConnectedDisplayEnablerPolicy.TYPE_EXTERNAL, false));
        assertFalse(ConnectedDisplayEnablerPolicy.isCandidateDisabledExternalDisplay(
                11, "scrcpy", ConnectedDisplayEnablerPolicy.TYPE_VIRTUAL, false));
    }

    @Test
    public void identifiesStandbyOffPhysicalExternalDisplayOnlyWhenPrimaryIsOn() {
        assertTrue(ConnectedDisplayEnablerPolicy.isStandbyExternalDisplayForWake(
                2, "2489W1", ConnectedDisplayEnablerPolicy.TYPE_EXTERNAL,
                ConnectedDisplayEnablerPolicy.STATE_OFF, true));
        // Never wake external display while primary tablet display is asleep
        assertFalse(ConnectedDisplayEnablerPolicy.isStandbyExternalDisplayForWake(
                2, "2489W1", ConnectedDisplayEnablerPolicy.TYPE_EXTERNAL,
                ConnectedDisplayEnablerPolicy.STATE_OFF, false));
        // Already ON display does not need power-on
        assertFalse(ConnectedDisplayEnablerPolicy.isStandbyExternalDisplayForWake(
                2, "2489W1", ConnectedDisplayEnablerPolicy.TYPE_EXTERNAL, 2, true));
        // Virtual/internal displays are never touched
        assertFalse(ConnectedDisplayEnablerPolicy.isStandbyExternalDisplayForWake(
                5, "OpalWin-1", ConnectedDisplayEnablerPolicy.TYPE_EXTERNAL,
                ConnectedDisplayEnablerPolicy.STATE_OFF, true));
    }

}
