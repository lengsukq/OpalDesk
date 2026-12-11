package io.github.lengsukq.opaldesk.input

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowKeyEventDeduplicatorTest {
    private val key = WindowKeyEventStamp(KeySequenceId(5, 29, 30), 0, 100L, 100L, 0, 0)

    @Test fun exactDuplicateOnlyPreservesFastTapsAndRepeatAndUp() {
        val dedup = WindowKeyEventDeduplicator()
        dedup.record(key)
        assertTrue(dedup.alreadyForwarded(key))
        assertFalse(dedup.alreadyForwarded(key.copy(action = 1)))
        assertFalse(dedup.alreadyForwarded(key.copy(repeatCount = 1)))
        assertFalse(dedup.alreadyForwarded(key.copy(downTime = 101L, eventTime = 101L)))
        assertFalse(dedup.alreadyForwarded(key.copy(sequence = KeySequenceId(6, 29, 30))))
    }

    @Test fun memoryIsBoundedAndClearedWithSession() {
        val dedup = WindowKeyEventDeduplicator(2)
        dedup.record(key)
        dedup.record(key.copy(eventTime = 101L))
        dedup.record(key.copy(eventTime = 102L))
        assertFalse(dedup.alreadyForwarded(key))
        assertTrue(dedup.alreadyForwarded(key.copy(eventTime = 102L)))
        dedup.clear()
        assertFalse(dedup.alreadyForwarded(key.copy(eventTime = 102L)))
    }
}
