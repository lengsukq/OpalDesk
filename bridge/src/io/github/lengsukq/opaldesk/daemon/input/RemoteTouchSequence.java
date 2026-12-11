package io.github.lengsukq.opaldesk.daemon.input;

import android.view.MotionEvent;
import java.util.function.Supplier;
import java.util.function.Function;
import java.util.function.BiConsumer;

/** Session-owned touch route shared by OpalCast and Moonlight. Only DOWN selects a route. */
public final class RemoteTouchSequence {
    private RemoteInputHitMap hit;
    private long downTime;
    private boolean cancelled;

    public boolean isDirect() { return hit != null; }

    /** null: use the desktop; true: the whole event belongs to the direct sequence (even if cancelled). */
    public Boolean route(PerDisplayInputRouter router, MotionEvent event, int display, int width, int height, boolean allowStart) {
        return routeState(event.getActionMasked(), event.getDownTime(), display, width, height,
                allowStart && event.getPointerCount() == 1,
                () -> router.resolveDirectRemoteTouch(display, width, height, event.getX(), event.getY()),
                candidate -> router.dispatchDirectRemoteTouch(candidate, event), router::cancelDirectRemoteTouch);
    }

    /** Pure state transition: protocol tests do not require a platform MotionEvent. */
    Boolean routeState(int action, long eventDownTime, int display, int width, int height, boolean allowStart,
            Supplier<RemoteInputHitMap> resolve, Function<RemoteInputHitMap, Boolean> dispatch,
            BiConsumer<RemoteInputHitMap, Long> abort) {
        if (hit == null) {
            if (!allowStart || action != MotionEvent.ACTION_DOWN) return null;
            RemoteInputHitMap candidate = resolve.get();
            if (candidate == null) return null;
            Boolean accepted = dispatch.apply(candidate);
            if (accepted == null) return null;
            hit = candidate;
            downTime = eventDownTime;
            cancelled = false;
            if (!accepted) cancelState(abort);
            return true;
        }
        // Delayed packets from another gesture must not cancel or finish the current one.
        if (eventDownTime != downTime) return true;
        if (action == MotionEvent.ACTION_DOWN) return true;
        if (display != hit.desktopDisplay || width != hit.desktopWidth || height != hit.desktopHeight) {
            cancelState(abort);
        } else if (!cancelled) {
            if (!Boolean.TRUE.equals(dispatch.apply(hit))) cancelState(abort);
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            hit = null;
            downTime = 0;
            cancelled = false;
        }
        return true;
    }

    /** Abort target delivery, but continue consuming the original wire sequence through UP/CANCEL. */
    public void cancel(PerDisplayInputRouter router) {
        cancelState(router::cancelDirectRemoteTouch);
    }

    private void cancelState(BiConsumer<RemoteInputHitMap, Long> abort) {
        if (hit != null && !cancelled) abort.accept(hit, downTime);
        cancelled = true;
    }

    public void finish(PerDisplayInputRouter router) {
        cancel(router);
        hit = null;
        downTime = 0;
        cancelled = false;
    }
}
