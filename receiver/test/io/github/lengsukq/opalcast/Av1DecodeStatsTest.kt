package io.github.lengsukq.opalcast

import io.github.lengsukq.opaldesk.net.Av1DecodeStats
import org.junit.Assert.assertEquals
import org.junit.Test

class Av1DecodeStatsTest {
    @Test fun matchesOutputAndDiscardsHiddenFrames() {
        val stats = Av1DecodeStats()
        stats.submit(1, 100)
        stats.submit(2, 110)
        stats.submit(3, 120)
        stats.output(2, 130)
        assertEquals(20, stats.decodeMs())
        assertEquals(1, stats.pendingCount())
        stats.output(3, 140)
        assertEquals(20, stats.decodeMs())
        assertEquals(0, stats.pendingCount())
    }

    @Test fun pendingDiagnosticsNeverGrowWithoutBound() {
        val stats = Av1DecodeStats()
        repeat(1000) { stats.submit(it.toLong(), it.toLong()) }
        assertEquals(64, stats.pendingCount())
        stats.output(999, 1010)
        assertEquals(0, stats.pendingCount())
    }
}
