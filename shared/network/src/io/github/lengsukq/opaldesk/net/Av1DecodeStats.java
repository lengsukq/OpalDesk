package io.github.lengsukq.opaldesk.net;

/** AV1-only bounded submit-to-output latency diagnostics. No per-frame allocation. */
public final class Av1DecodeStats {
    private final long[] timestamps = new long[64];
    private final long[] submitted = new long[64];
    private final boolean[] used = new boolean[64];
    private int cursor;
    private long lastReport;
    private volatile int decodeMs;
    private volatile int pendingCount;

    public synchronized void submit(long timestampUs, long nowMs) {
        if (!used[cursor]) pendingCount++;
        used[cursor] = true;
        timestamps[cursor] = timestampUs;
        submitted[cursor] = nowMs;
        cursor = (cursor + 1) % timestamps.length;
    }

    public synchronized boolean output(long timestampUs, long nowMs) {
        long start = -1;
        for (int i = 0; i < timestamps.length; i++) {
            if (!used[i]) continue;
            if (timestamps[i] == timestampUs) start = submitted[i];
            if (timestamps[i] <= timestampUs) {
                used[i] = false;
                pendingCount--;
            }
        }
        if (start < 0) return false;
        int sample = (int) Math.max(0, Math.min(10000, nowMs - start));
        decodeMs = decodeMs == 0 ? sample : (decodeMs * 9 + sample) / 10;
        if (nowMs - lastReport < 5000) return false;
        lastReport = nowMs;
        return true;
    }

    public int decodeMs() { return decodeMs; }
    public int pendingCount() { return pendingCount; }
}
