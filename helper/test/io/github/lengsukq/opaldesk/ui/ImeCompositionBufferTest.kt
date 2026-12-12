package io.github.lengsukq.opaldesk.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ImeCompositionBufferTest {
    @Test fun finishingCompositionCommitsFirstCharacterExactlyOnce() {
        val buffer = ImeCompositionBuffer()
        buffer.update("你")
        assertEquals("你", buffer.finish())
        assertEquals("", buffer.finish())
    }

    @Test fun explicitCommitReplacesCompositionWithoutDuplicate() {
        val buffer = ImeCompositionBuffer()
        buffer.update("ni")
        assertEquals("你好", buffer.commit("你好"))
        assertEquals("", buffer.finish())
    }

    @Test fun closedOrCancelledConnectionDoesNotReplayText() {
        val buffer = ImeCompositionBuffer()
        buffer.update("a")
        buffer.discard()
        assertEquals("", buffer.finish())
        buffer.update("b")
        buffer.update("")
        assertEquals("", buffer.finish())
    }
}
