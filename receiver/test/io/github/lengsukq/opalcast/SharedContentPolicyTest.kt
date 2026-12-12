package io.github.lengsukq.opalcast

import io.github.lengsukq.opalcast.net.SharedContentPolicy
import org.junit.Assert.*
import org.junit.Test

class SharedContentPolicyTest {
    @Test fun keepsSharedFilesInsideDownloads() {
        assertEquals("/sdcard/Download/报告.pdf", SharedContentPolicy.destination("报告.pdf"))
        for (name in listOf("", "..", "../secret", "a/b", "a\\b", ".hidden", "a\u0000b", "a".repeat(256)))
            assertNull(SharedContentPolicy.destination(name))
    }
    @Test fun boundsClipboardText() {
        assertTrue(SharedContentPolicy.validText("https://example.com"))
        assertFalse(SharedContentPolicy.validText(""))
        assertFalse(SharedContentPolicy.validText("中".repeat(100000)))
    }
}
