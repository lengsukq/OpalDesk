package io.github.lengsukq.opaldesk.daemon.stream;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import static org.junit.Assert.*;

public class HostShareResumeTest {
    private static final String ABC = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    @Test public void verifiedPrefixLeavesStreamAtSuffix() throws Exception {
        ByteArrayInputStream source = new ByteArrayInputStream("abcdef".getBytes(StandardCharsets.UTF_8));
        assertEquals(3L, HostShareResume.verify(source, "3:6:" + ABC, 6, () -> false));
        assertEquals('d', source.read());
    }
    @Test public void invalidCheckpointCannotReadSuffix() {
        for (String descriptor : new String[]{"0:6:" + ABC, "3:7:" + ABC, "7:6:" + ABC, "3:6:" + "0".repeat(64), "invalid"}) {
            assertThrows(IOException.class, () -> HostShareResume.verify(new ByteArrayInputStream("abcdef".getBytes(StandardCharsets.UTF_8)), descriptor, 6, () -> false));
        }
        assertThrows(IOException.class, () -> HostShareResume.verify(new ByteArrayInputStream("abcdef".getBytes(StandardCharsets.UTF_8)), "3:6:" + ABC, 6, () -> true));
    }
}
