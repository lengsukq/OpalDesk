package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Test

class StagePreviewSamplingPolicyTest {
    @Test fun preservesSmallGroupRateAndDistributesLargerGroups() {
        assertEquals(200L, StagePreviewSamplingPolicy.nextDelayMs(1, 1))
        assertEquals(100L, StagePreviewSamplingPolicy.nextDelayMs(2, 1))
        assertEquals(70L, StagePreviewSamplingPolicy.nextDelayMs(10, 1))
    }

    @Test fun backsOffSlowGpuReadback() {
        assertEquals(600L, StagePreviewSamplingPolicy.nextDelayMs(3, 24))
        assertEquals(600L, StagePreviewSamplingPolicy.nextDelayMs(1, 100))
    }
}
