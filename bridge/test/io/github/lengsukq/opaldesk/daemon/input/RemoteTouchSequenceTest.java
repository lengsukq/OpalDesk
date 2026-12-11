package io.github.lengsukq.opaldesk.daemon.input;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import org.junit.Test;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class RemoteTouchSequenceTest {
    private final IntRect all = new IntRect(0,0,1920,1080);
    private final RemoteInputHitMap hit = new RemoteInputHitMap(1,100,10,1920,1080,2,11,20,"uid",1280,720,"FULLSCREEN",all,all,all);
    private final RemoteTouchSequence route = new RemoteTouchSequence();
    private final AtomicInteger sends = new AtomicInteger(), cancels = new AtomicInteger();
    private Boolean step(int action, long down, int width, Boolean result) {
        return route.routeState(action, down, 10, width, 1080, true, () -> hit,
                h -> { assertSame(hit,h); sends.incrementAndGet(); return result; },
                (h,t) -> { assertSame(hit,h); cancels.incrementAndGet(); });
    }
    @Test public void multiPointerSequenceUsesOneTargetAndTerminalReleases() {
        assertNull(step(2,100,1920,true));
        for (int action : new int[]{0,5,2,6,1}) assertEquals(Boolean.TRUE,step(action,100,1920,true));
        assertEquals(5,sends.get());
        assertEquals(0,cancels.get());
        assertFalse(route.isDirect());
    }
    @Test public void invalidationConsumesRestWithoutDesktopFallback() {
        assertEquals(Boolean.TRUE,step(0,100,1920,true));
        assertEquals(Boolean.TRUE,step(2,100,1080,true));
        assertEquals(Boolean.TRUE,step(5,100,1920,true));
        assertEquals(Boolean.TRUE,step(1,100,1920,true));
        assertEquals(1,sends.get());
        assertEquals(1,cancels.get());
        assertFalse(route.isDirect());
    }
    @Test public void rejectedStartMayFallbackOnlyBeforeInjectionAttempt() {
        assertNull(step(0,100,1920,null));
        assertFalse(route.isDirect());
        assertEquals(Boolean.TRUE,step(0,200,1920,false));
        assertEquals(Boolean.TRUE,step(1,200,1920,true));
        assertEquals(2,sends.get());
        assertEquals(1,cancels.get());
    }
    @Test public void staleTerminalCannotReleaseNewContact() {
        assertEquals(Boolean.TRUE,step(0,200,1920,true));
        assertEquals(Boolean.TRUE,step(1,100,1920,true));
        assertTrue(route.isDirect());
        assertEquals(Boolean.TRUE,step(1,200,1920,true));
        assertFalse(route.isDirect());
        assertEquals(2,sends.get());
        assertEquals(0,cancels.get());
    }
}
