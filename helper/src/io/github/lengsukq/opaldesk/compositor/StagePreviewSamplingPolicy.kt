package io.github.lengsukq.opaldesk.compositor

internal object StagePreviewSamplingPolicy {
    /** Keep at most the old three captures per 200ms, distributed one at a time. */
    fun nextDelayMs(count: Int, captureMs: Long): Long =
        if (captureMs >= 24L) 600L else (200L / count.coerceIn(1, 3)).coerceAtLeast(70L)
}
