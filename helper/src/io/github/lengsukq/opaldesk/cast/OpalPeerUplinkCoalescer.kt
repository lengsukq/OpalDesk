package io.github.lengsukq.opaldesk.cast

/**
 * Pure-JVM frame record queued on the Android peer uplink sender channel.
 */
internal class OpalPeerUplinkFrame(
    val type: Int,
    val flags: Int,
    val tsUs: Long,
    val payload: ByteArray,
    val onFlushed: (() -> Unit)? = null,
)

/**
 * Pure-JVM uplink pointer/touch move coalescer for [OpalCastPeerClient].
 */
internal object OpalPeerUplinkCoalescer {
    const val TYPE_INPUT_MOUSE = 0x23
    const val TYPE_INPUT_TOUCH = 0x24
    const val MOUSE_MOVE_ABS = 0
    const val TOUCH_MOVE = 2

    /**
     * Collapses adjacent pure pointer-move frames in [raw] into [out] while strictly preserving
     * ordering and every discrete event (DOWN, UP, POINTER_DOWN/UP, button changes, scroll, key, control).
     */
    fun coalesceBatch(raw: List<OpalPeerUplinkFrame>, out: MutableList<OpalPeerUplinkFrame>) {
        for (pkt in raw) {
            if (out.isNotEmpty() && canReplacePreviousMove(out[out.lastIndex], pkt)) {
                out[out.lastIndex] = pkt
            } else {
                out.add(pkt)
            }
        }
    }

    fun canReplacePreviousMove(prev: OpalPeerUplinkFrame, next: OpalPeerUplinkFrame): Boolean {
        if (prev.type != next.type) return false
        return when (prev.type) {
            TYPE_INPUT_TOUCH -> isSameTouchMoveShape(prev.payload, next.payload)
            TYPE_INPUT_MOUSE -> isSameMouseMoveButtons(prev.payload, next.payload)
            else -> false
        }
    }

    private fun isSameTouchMoveShape(prev: ByteArray, next: ByteArray): Boolean {
        if (prev.size < 3 || next.size < 3) return false
        val prevAction = prev[0].toInt() and 0xFF
        val nextAction = next[0].toInt() and 0xFF
        return prevAction == TOUCH_MOVE && nextAction == TOUCH_MOVE && prev[2] == next[2]
    }

    private fun isSameMouseMoveButtons(prev: ByteArray, next: ByteArray): Boolean {
        if (prev.size < 13 || next.size < 13) return false
        val prevAction = prev[0].toInt() and 0xFF
        val nextAction = next[0].toInt() and 0xFF
        if (prevAction != MOUSE_MOVE_ABS || nextAction != MOUSE_MOVE_ABS) return false
        // Mouse buttons bitmask lives at payload offset 9..12 (Big-Endian int32).
        return prev[9] == next[9] && prev[10] == next[10] && prev[11] == next[11] && prev[12] == next[12]
    }
}
