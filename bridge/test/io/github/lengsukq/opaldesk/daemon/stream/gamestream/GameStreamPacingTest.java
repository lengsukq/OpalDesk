package io.github.lengsukq.opaldesk.extensions.moonlight;

import io.github.lengsukq.opaldesk.daemon.stream.gamestream.*;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import org.junit.Test;
import static org.junit.Assert.*;

public class GameStreamPacingTest {
    @Test public void desktopDpiFollowsOutputNotPhone() {
        assertEquals(160,DisplayGeometryUtil.computeGameStreamDesktopDpi(1920,1080));
        assertEquals(213,DisplayGeometryUtil.computeGameStreamDesktopDpi(2560,1440));
        assertEquals(320,DisplayGeometryUtil.computeGameStreamDesktopDpi(3840,2160));
        assertEquals(281,DisplayGeometryUtil.computeGameStreamDesktopDpi(3024,1900));
    }
    @Test public void audioDeadlinesStaySpacedAfterStall() {
        for(int ms:new int[]{5,10}){
            GameStreamAudioClock clock=new GameStreamAudioClock(ms,0);
            long period=ms*1_000_000L;
            for(int i=1;i<=200;i++){
                assertEquals(i*period,clock.deadlineNs());
                assertFalse(clock.advance(i*period));
            }
            long late=clock.deadlineNs()+4*period;
            assertTrue(clock.advance(late));
            assertEquals(late+period/2,clock.deadlineNs());
            long next=clock.deadlineNs();
            assertFalse(clock.advance(next));
            assertEquals(next+period/2,clock.deadlineNs());
            // Keep recovering in spaced packets until the ideal phase is restored.
            for(int i=0;i<20;i++)clock.advance(clock.deadlineNs());
            long normal=clock.deadlineNs();
            clock.advance(normal);
            assertEquals(normal+period,clock.deadlineNs());
        }
    }
    @Test public void largeVideoFramesSpreadPacketsButSmallFramesStayImmediate() {
        GameStreamVideoPacer pacer=new GameStreamVideoPacer(80,60);
        long now=1_000_000_000L;
        assertEquals(0,pacer.delayNs(now));
        for(int i=1;i<8;i++)assertEquals(0,pacer.delayNs(now));
        assertEquals(200_000,pacer.delayNs(now));
        for(int i=9;i<16;i++)assertEquals(0,pacer.delayNs(now+200_000));
        assertEquals(200_000,pacer.delayNs(now+200_000));
        GameStreamVideoPacer small=new GameStreamVideoPacer(9,60);
        for(int i=0;i<9;i++)assertEquals(0,small.delayNs(now));
    }
    @Test public void largeKeyframeBurstKeepsOriginalBoundedPacing() {
        long now=1_000_000_000L;
        GameStreamVideoPacer huge=new GameStreamVideoPacer(320,60);
        for(int i=0;i<8;i++) assertEquals(0,huge.delayNs(now));
        assertEquals(200_000,huge.delayNs(now));
        for(int i=9;i<312;i++) huge.delayNs(now);
        assertEquals(7_800_000,huge.delayNs(now));
    }
    @Test public void estimatedWirePacketCountMatchesPacketizer() throws Exception {
        for(int size:new int[]{100,16384,200000,700000}){
            GameStreamVideoPacketizer p=new GameStreamVideoPacketizer(1392,20,2);
            byte[] frame=new byte[size];frame[3]=1;
            java.util.concurrent.atomic.AtomicInteger count=new java.util.concurrent.atomic.AtomicInteger();
            p.sendFrame(frame,true,0,bytes->count.incrementAndGet());
            assertEquals(count.get(),p.estimatedPackets(size));
        }
    }
}
