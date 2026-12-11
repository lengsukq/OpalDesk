package io.github.lengsukq.opaldesk.net;

/** One pending downgrade per media session; config for a different codec acknowledges it. */
public final class Av1FallbackRetry {
    public enum Action { NONE, SEND, TIMEOUT }
    private boolean pending;
    private long requestedAt;
    private long lastSendAt;
    private boolean sent;

    public synchronized void request(long nowMs) {
        if (pending) return;
        pending = true;
        requestedAt = nowMs;
        sent = false;
    }

    public synchronized void acknowledge(int codecId) {
        if (codecId == 1 || codecId == 2) pending = false;
    }

    public synchronized Action poll(long nowMs) {
        if (!pending) return Action.NONE;
        if (nowMs - requestedAt >= 10_000) {
            pending = false;
            return Action.TIMEOUT;
        }
        if (!sent || nowMs - lastSendAt >= 1_000) {
            sent = true;
            lastSendAt = nowMs;
            return Action.SEND;
        }
        return Action.NONE;
    }
}
