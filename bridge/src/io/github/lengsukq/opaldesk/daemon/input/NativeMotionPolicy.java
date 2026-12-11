package io.github.lengsukq.opaldesk.daemon.input;

/** Native MotionEvent action allowlist, also JVM-testable without Android framework. */
final class NativeMotionPolicy {
    static boolean isSupportedAction(int action) {
        return action == 0 || action == 1 || action == 2 || action == 3
                || action == 5 || action == 6 || action == 7 || action == 8
                || action == 9 || action == 10 || action == 11 || action == 12;
    }
    static boolean isButtonEdge(int action) { return action == 11 || action == 12; }
    static boolean isTerminal(int action) { return action == 1 || action == 3; }
    /** Hover and wheel events have no preceding contact DOWN. */
    static boolean isIndependentGeneric(int action) { return action == 7 || action == 8 || action == 9 || action == 10; }

    /** Each native edge describes exactly one button and the resulting complete held mask. */
    interface MouseEdgeSink { boolean send(int button, int heldMask, boolean pressed); }
    static boolean emitMouseEdges(int before, int after, MouseEdgeSink sink) {
        int remaining = before, changed = before ^ after;
        boolean ok = true;
        while (changed != 0) {
            int bit = Integer.lowestOneBit(changed); changed &= ~bit;
            remaining ^= bit;
            ok &= sink.send(bit, remaining, (after & bit) != 0);
        }
        return ok;
    }
}
