package io.github.lengsukq.opaldesk.daemon.sink;

import org.junit.Test;
import static org.junit.Assert.*;

public class Av1ObuTest {
    @Test public void recognizesSequenceHeaderAfterTemporalDelimiter() {
        byte[] data = {0x12, 0, 0x0a, 1, 0x11, 0x32, 1, 0x22};
        assertTrue(Av1Obu.hasSequenceHeader(data, data.length));
        assertArrayEquals(new byte[]{0x0a, 1, 0x11}, Av1Obu.extractSequenceHeader(data, data.length));
        assertTrue(Av1Obu.hasFrameData(data, data.length));
        assertFalse(Av1Obu.hasFrameData(data, 5));
        assertNull(Av1Obu.extractSequenceHeader(data, data.length - 1));
    }
    @Test public void rejectsInvalidAndTruncatedObus() {
        assertFalse(Av1Obu.hasSequenceHeader(new byte[]{0x0a, 2, 0x11}, 3));
        assertFalse(Av1Obu.hasSequenceHeader(new byte[]{0x08, 1, 0x11}, 3));
        assertFalse(Av1Obu.hasSequenceHeader(new byte[]{0x0a, (byte) 0x80}, 2));
        assertFalse(Av1Obu.hasSequenceHeader(new byte[]{0x32, 1, 0x11}, 3));
        assertFalse(Av1Obu.hasSequenceHeader(new byte[]{0x0a, 0}, 2));
        assertFalse(Av1Obu.hasSequenceHeader(new byte[]{0x0a, 1, 0x11}, 4));
    }
}
