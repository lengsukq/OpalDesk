package io.github.lengsukq.opaldesk.input

/** Tracks the consumer of a physical key until its sequence ends. */
internal data class KeySequenceId(val deviceId: Int, val keyCode: Int, val scanCode: Int)

/** Identifies a physical Android event, not merely a key or a short time window. */
internal data class WindowKeyEventStamp(
    val sequence: KeySequenceId,
    val action: Int,
    val downTime: Long,
    val eventTime: Long,
    val repeatCount: Int,
    val metaState: Int,
)

/** Host Activity, Presentation and IME routing may observe the same key event. */
internal class WindowKeyEventDeduplicator(private val capacity: Int = 64) {
    private val forwarded = LinkedHashSet<WindowKeyEventStamp>()
    init { require(capacity > 0) }
    @Synchronized fun alreadyForwarded(stamp: WindowKeyEventStamp): Boolean = stamp in forwarded
    @Synchronized fun record(stamp: WindowKeyEventStamp) {
        if (forwarded.add(stamp) && forwarded.size > capacity) {
            forwarded.remove(forwarded.first())
        }
    }
    @Synchronized fun clear() = forwarded.clear()
}

internal class KeySequenceOwners<T> {
    private val owners = mutableMapOf<KeySequenceId, T>()

    @Synchronized fun remember(id: KeySequenceId, owner: T) {
        owners[id] = owner
    }

    @Synchronized fun owner(id: KeySequenceId): T? = owners[id]

    @Synchronized fun finish(id: KeySequenceId): T? = owners.remove(id)

    @Synchronized fun clear() { owners.clear() }
}
