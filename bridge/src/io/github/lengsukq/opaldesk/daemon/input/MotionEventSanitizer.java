package io.github.lengsukq.opaldesk.daemon.input;

/**
 * Pure normalization helpers for motion event flags and per-pointer contact geometry
 * reconstructed across the helper <-> daemon Binder boundary.
 */
public final class MotionEventSanitizer {

    /** MotionEvent.FLAG_CANCELED (0x20), forwarded for palm-rejection cancellation semantics. */
    public static final int FLAG_CANCELED = 0x20;

    static final int TOOL_TYPE_FINGER = 1;
    static final int TOOL_TYPE_STYLUS = 2;
    static final int TOOL_TYPE_MOUSE = 3;
    static final int TOOL_TYPE_ERASER = 4;

    private static final int ACTION_UP = 1;
    private static final int ACTION_CANCEL = 3;
    private static final int ACTION_HOVER_MOVE = 7;
    private static final int ACTION_SCROLL = 8;
    private static final int ACTION_HOVER_ENTER = 9;
    private static final int ACTION_HOVER_EXIT = 10;

    private static final float FINGER_DEFAULT_AXIS_PX = 16.0f;
    private static final float FINGER_MIN_AXIS_PX = 4.0f;
    private static final float FINGER_MAX_AXIS_PX = 80.0f;
    private static final float STYLUS_MIN_AXIS_PX = 1.0f;
    private static final float STYLUS_MAX_AXIS_PX = 24.0f;

    private MotionEventSanitizer() {
    }

    /**
     * Retains only safe semantic flags (currently {@link #FLAG_CANCELED}) and strips
     * window-obscured / tainted flags that can cause target apps to reject injected input.
     */
    public static int sanitizeForwardedMotionFlags(int rawFlags) {
        return rawFlags & FLAG_CANCELED;
    }

    /**
     * Normalizes touchMajor/touchMinor values in target display pixel coordinates.
     *
     * @return sanitized positive axis size during contact, or {@code 0f} for release/hover/mouse.
     */
    public static float sanitizeTouchAxis(int actionMasked, int toolType, float rawValue) {
        if (actionMasked == ACTION_UP
                || actionMasked == ACTION_CANCEL
                || actionMasked == ACTION_HOVER_MOVE
                || actionMasked == ACTION_SCROLL
                || actionMasked == ACTION_HOVER_ENTER
                || actionMasked == ACTION_HOVER_EXIT
                || toolType == TOOL_TYPE_MOUSE) {
            return 0.0f;
        }
        boolean valid = Float.isFinite(rawValue) && rawValue > 0.0f;
        if (toolType == TOOL_TYPE_FINGER) {
            if (!valid) {
                return FINGER_DEFAULT_AXIS_PX;
            }
            return clamp(rawValue, FINGER_MIN_AXIS_PX, FINGER_MAX_AXIS_PX);
        }
        if (toolType == TOOL_TYPE_STYLUS || toolType == TOOL_TYPE_ERASER) {
            if (!valid) {
                return 0.0f;
            }
            return clamp(rawValue, STYLUS_MIN_AXIS_PX, STYLUS_MAX_AXIS_PX);
        }
        return 0.0f;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
