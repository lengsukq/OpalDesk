package io.github.lengsukq.opaldesk.extensions.moonlight;

import io.github.lengsukq.opaldesk.daemon.stream.gamestream.*;

/** Frame-local bounded pacing for UDP data and repair packets. */
final class GameStreamVideoPacer {
    private final int packets;
    private final long windowNs;
    private long startNs;
    private int sent;
    GameStreamVideoPacer(int packets,int fps) {
        this.packets=packets;
        // Keep ordinary frames low-latency, but spread large keyframes / FEC bursts
        // over the original bounded window instead of compressing every frame into 2 ms.
        long burstBudgetNs = Math.max(2_000_000L, Math.min(8_000_000L, 25_000L * packets));
        this.windowNs=fps>0&&packets>=16?Math.min(burstBudgetNs,500_000_000L/fps):0L;
    }
    long delayNs(long now) {
        int index=sent++;
        if(index==0){startNs=now;return 0;}
        if(windowNs==0||index%8!=0||index>=packets)return 0;
        return Math.max(0,startNs+windowNs*index/packets-now);
    }
}
