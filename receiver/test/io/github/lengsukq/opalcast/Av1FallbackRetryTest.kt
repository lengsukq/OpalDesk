package io.github.lengsukq.opalcast

import io.github.lengsukq.opaldesk.net.Av1FallbackRetry
import io.github.lengsukq.opaldesk.net.Av1FallbackRetry.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class Av1FallbackRetryTest {
    @Test fun retriesEvenWhenPreviousControlRequestIsLostAndStopsOnAck() {
        val retry = Av1FallbackRetry()
        retry.request(0)
        assertEquals(Action.SEND, retry.poll(0))
        assertEquals(Action.NONE, retry.poll(999))
        retry.request(999) // duplicate errors do not postpone the deadline
        retry.acknowledge(3) // stale AV1 VIDEO_CONFIG is not an acknowledgment
        assertEquals(Action.SEND, retry.poll(1000))
        retry.acknowledge(2)
        assertEquals(Action.NONE, retry.poll(2000))
        retry.request(3000)
        assertEquals(Action.SEND, retry.poll(3000))
        retry.acknowledge(1)
        assertEquals(Action.NONE, retry.poll(30000))
    }

    @Test fun timeoutIsBoundedDespiteRepeatedErrors() {
        val retry = Av1FallbackRetry()
        retry.request(100)
        assertEquals(Action.SEND, retry.poll(100))
        retry.request(9000)
        assertEquals(Action.SEND, retry.poll(10099))
        assertEquals(Action.TIMEOUT, retry.poll(10100))
        assertEquals(Action.NONE, retry.poll(10101))
    }
}
