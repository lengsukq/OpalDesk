package io.github.lengsukq.opaldesk.daemon.platform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM filtering and {@code cmd display get-displays} parser for discovering connected physical
 * external displays left in the disabled state ({@code isEnabled=false}) on Android 15–17 when a
 * user cancels the system "Mirror display?" confirmation dialog.
 */
public final class ConnectedDisplayEnablerPolicy {
    public static final int TYPE_UNKNOWN = 0;
    public static final int TYPE_INTERNAL = 1;
    public static final int TYPE_EXTERNAL = 2;
    public static final int TYPE_WIFI = 3;
    public static final int TYPE_OVERLAY = 4;
    public static final int TYPE_VIRTUAL = 5;
    public static final int STATE_OFF = 1;

    public static final String DISPLAY_CATEGORY_ALL_INCLUDING_DISABLED =
            "android.hardware.display.category.ALL_INCLUDING_DISABLED";

    private static final Pattern DISPLAY_HEADER_PATTERN =
            Pattern.compile("Display\\s+(?:id\\s+)?(\\d+)\\s*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_ID_FIELD_PATTERN =
            Pattern.compile("\\bdisplayId\\s*[=:]?\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUOTED_NAME_PATTERN =
            Pattern.compile("DisplayInfo\\{\"([^\"]*)\"");
    private static final Pattern TYPE_PATTERN =
            Pattern.compile("\\btype\\s*[=:]?\\s*([A-Z_]+|\\d+)");

    private ConnectedDisplayEnablerPolicy() {}

    /**
     * Returns {@code true} iff a display metadata record represents a disabled physical external
     * display that is safe to re-enable via {@code enableConnectedDisplay(displayId)}.
     */
    public static boolean isCandidateDisabledExternalDisplay(
            int displayId,
            String name,
            int displayType,
            boolean alreadyEnabled) {
        if (displayId <= 0 || alreadyEnabled) return false;
        if (isInternalOrVirtualName(name)) return false;
        if (displayType == TYPE_EXTERNAL) return true;
        if (displayType == TYPE_INTERNAL
                || displayType == TYPE_VIRTUAL
                || displayType == TYPE_OVERLAY
                || displayType == TYPE_WIFI) {
            return false;
        }
        return false;
    }

    /**
     * Returns {@code true} iff an enabled physical external display is currently powered off
     * ({@code STATE_OFF}, e.g. after host screen-off -> screen-on while no Presentation window is
     * attached yet) and safe to wake via {@code cmd display power-on <id>} because Display 0 is on.
     */
    public static boolean isStandbyExternalDisplayForWake(
            int displayId,
            String name,
            int displayType,
            int displayState,
            boolean primaryDisplayOn) {
        if (!primaryDisplayOn || displayId <= 0) return false;
        if (displayState != STATE_OFF) return false;
        if (isInternalOrVirtualName(name)) return false;
        return displayType == TYPE_EXTERNAL;
    }

    public static boolean isInternalOrVirtualName(String name) {
        if (name == null || name.isEmpty()) return false;
        String clean = name.trim();
        if (clean.startsWith("OpalWin-")
                || clean.startsWith("OpalDesk-")
                || clean.startsWith("OpalCast")) {
            return true;
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        return lower.contains("virtual")
                || lower.contains("overlay")
                || lower.contains("scrcpy")
                || lower.contains("built-in")
                || lower.contains("builtin");
    }

    /**
     * Parses {@code cmd display get-displays [-t EXTERNAL | -c ALL_INCLUDING_DISABLED]} output and
     * returns the ordered unique list of connected physical external display IDs that are currently
     * disabled (either explicitly marked {@code isEnabled false} / {@code disabled} or absent from
     * {@code enabledDisplayIds}).
     */
    public static List<Integer> parseDisabledExternalDisplayIdsFromCmdOutput(
            String cmdOutput,
            Set<Integer> enabledDisplayIds) {
        if (cmdOutput == null || cmdOutput.isEmpty()) {
            return Collections.emptyList();
        }
        Set<Integer> enabled = (enabledDisplayIds != null) ? enabledDisplayIds : Collections.emptySet();
        Set<Integer> result = new LinkedHashSet<>();

        for (String rawLine : cmdOutput.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;

            int displayId = extractDisplayId(line);
            if (displayId <= 0) continue;

            String name = extractQuotedName(line);
            if (isInternalOrVirtualName(name)) continue;

            int type = extractDisplayType(line);
            if (type != TYPE_EXTERNAL) continue;

            boolean explicitlyDisabled = isExplicitlyDisabled(line);
            boolean explicitlyEnabled = isExplicitlyEnabled(line);
            boolean inEnabledSet = enabled.contains(displayId);

            if (explicitlyDisabled || (!explicitlyEnabled && !inEnabledSet)) {
                result.add(displayId);
            }
        }
        return new ArrayList<>(result);
    }

    private static int extractDisplayId(String line) {
        Matcher header = DISPLAY_HEADER_PATTERN.matcher(line);
        if (header.find()) {
            return parsePositiveInt(header.group(1));
        }
        Matcher field = DISPLAY_ID_FIELD_PATTERN.matcher(line);
        if (field.find()) {
            return parsePositiveInt(field.group(1));
        }
        return -1;
    }

    private static String extractQuotedName(String line) {
        Matcher m = QUOTED_NAME_PATTERN.matcher(line);
        return m.find() ? m.group(1) : "";
    }

    private static int extractDisplayType(String line) {
        Matcher m = TYPE_PATTERN.matcher(line);
        while (m.find()) {
            String tok = m.group(1);
            if ("EXTERNAL".equalsIgnoreCase(tok) || "2".equals(tok)) return TYPE_EXTERNAL;
            if ("INTERNAL".equalsIgnoreCase(tok) || "1".equals(tok)) return TYPE_INTERNAL;
            if ("WIFI".equalsIgnoreCase(tok) || "3".equals(tok)) return TYPE_WIFI;
            if ("OVERLAY".equalsIgnoreCase(tok) || "4".equals(tok)) return TYPE_OVERLAY;
            if ("VIRTUAL".equalsIgnoreCase(tok) || "5".equals(tok)) return TYPE_VIRTUAL;
        }
        return TYPE_UNKNOWN;
    }

    private static boolean isExplicitlyDisabled(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return lower.contains("isenabled false")
                || lower.contains("isenabled=false")
                || lower.contains("enabled=false")
                || lower.contains("enabled false")
                || lower.contains("(disabled)");
    }

    private static boolean isExplicitlyEnabled(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return lower.contains("isenabled true")
                || lower.contains("isenabled=true")
                || lower.contains("enabled=true")
                || lower.contains("enabled true");
    }

    private static int parsePositiveInt(String s) {
        if (s == null || s.isEmpty()) return -1;
        try {
            int val = Integer.parseInt(s);
            return val > 0 ? val : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}
