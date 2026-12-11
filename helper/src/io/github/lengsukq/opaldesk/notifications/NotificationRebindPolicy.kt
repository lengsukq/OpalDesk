package io.github.lengsukq.opaldesk.notifications

internal object NotificationRebindPolicy {
    const val MIN_INTERVAL_MS = 30_000L
    fun shouldRequest(granted: Boolean, connected: Boolean, lastAttemptMs: Long?, nowMs: Long): Boolean =
        granted && !connected &&
            (lastAttemptMs == null || nowMs - lastAttemptMs >= MIN_INTERVAL_MS)
}
