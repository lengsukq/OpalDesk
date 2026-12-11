package io.github.lengsukq.opaldesk.daemon.input;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class RemoteMouseEdgesTest {
    @Test public void chordAndReleaseAllPreserveEachEdgeAndResultingMask() {
        List<String> edges = new ArrayList<>();
        NativeMotionPolicy.MouseEdgeSink sink = (bit, held, down) -> { edges.add(bit+":"+held+":"+down); return true; };
        assertTrue(NativeMotionPolicy.emitMouseEdges(0, 1, sink));
        assertTrue(NativeMotionPolicy.emitMouseEdges(1, 5, sink));
        assertTrue(NativeMotionPolicy.emitMouseEdges(5, 5, sink));
        assertTrue(NativeMotionPolicy.emitMouseEdges(5, 0, sink));
        assertEquals(List.of("1:1:true", "4:5:true", "1:4:false", "4:0:false"), edges);
    }
    @Test public void rejectedSupplementDoesNotSkipOtherButtonReleases() {
        List<Integer> edges = new ArrayList<>();
        assertFalse(NativeMotionPolicy.emitMouseEdges(7, 0, (bit, held, down) -> { edges.add(bit); return bit != 1; }));
        assertEquals(List.of(1, 2, 4), edges);
    }
}
