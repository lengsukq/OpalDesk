package io.github.lengsukq.opaldesk.compositor

import java.util.concurrent.atomic.AtomicReference

/**
 * Pure input normalization rules for forwarding touch, stylus, eraser, and hover events
 * into remote VirtualDisplay windows without OEM-specific heuristics.
 */
internal data class StylusHoverSnapshot(
    val pointerId: Int,
    val toolType: Int,
    val mappedX: Float,
    val mappedY: Float,
    val eventTimeMs: Long,
)

internal data class HoverThrottleState(
    val actionMasked: Int = -1,
    val eventTimeMs: Long = -1L,
    val moveEventTimeMs: Long = -1L,
)

internal enum class WindowMotionTransport { NATIVE, COMPATIBILITY, BLOCKED }

/** A protocol-generated event on the cast desktop is not a physical Android event.
 * A real peripheral attached to the host remains eligible for native forwarding. */
internal fun isRemoteProtocolInput(remoteDesktop: Boolean, deviceId: Int, virtualDevice: Boolean): Boolean =
    remoteDesktop && (deviceId <= 0 || virtualDevice)

/** System mode must never reconstruct an unavailable original event. */
internal fun selectWindowMotionTransport(
    strictSystem: Boolean,
    synthetic: Boolean,
    nativeEligible: Boolean,
): WindowMotionTransport = when {
    nativeEligible -> WindowMotionTransport.NATIVE
    strictSystem && !synthetic -> WindowMotionTransport.BLOCKED
    else -> WindowMotionTransport.COMPATIBILITY
}

internal class WindowHoverInputState {
    private val mouseHoverThrottle = AtomicReference(HoverThrottleState())
    private val stylusHoverThrottle = AtomicReference(HoverThrottleState())
    val activeStylusHover = AtomicReference<StylusHoverSnapshot?>(null)
    private var contactDownTime = -1L
    private var contactSource = 0
    private var lastScrollTime = -1L
    private var nativeDownTime = -1L
    private var contactTransport = WindowMotionTransport.COMPATIBILITY
    private var lastRawAction = -1
    private var lastRawEventTime = -1L
    private var lastRawDevice = Int.MIN_VALUE
    private var lastRawObserver = -1
    private var lastRawPayload = 0

    /** Select the transport at DOWN; never switch halfway through a contact. */
    @Synchronized
    fun selectContactTransport(action: Int, downTime: Long, candidate: WindowMotionTransport,
            strictSystem: Boolean = false): WindowMotionTransport {
        if (action == 0) {
            nativeDownTime = downTime
            contactTransport = candidate
        }
        val selected = if (nativeDownTime == downTime) contactTransport else
            if (strictSystem && candidate != WindowMotionTransport.COMPATIBILITY) WindowMotionTransport.BLOCKED
            else WindowMotionTransport.COMPATIBILITY
        if (action == 1 || action == 3) {
            if (nativeDownTime == downTime) {
                nativeDownTime = -1L
                contactTransport = WindowMotionTransport.COMPATIBILITY
            }
        }
        return selected
    }

    @Synchronized
    fun hasNativeContact(downTime: Long): Boolean =
        contactTransport == WindowMotionTransport.NATIVE && nativeDownTime == downTime

    /** Only suppress the second observer of an identical event, never successive events from one observer. */
    @Synchronized
    fun claimRawGeneric(action: Int, eventTime: Long, device: Int, observer: Int, payload: Int): Boolean {
        if (lastRawAction == action && lastRawEventTime == eventTime && lastRawDevice == device &&
            lastRawPayload == payload && lastRawObserver != observer) return false
        lastRawAction = action
        lastRawEventTime = eventTime
        lastRawDevice = device
        lastRawObserver = observer
        lastRawPayload = payload
        return true
    }

    @Synchronized
    fun resolveContactSource(actionMasked: Int, downTime: Long, candidate: Int): Int {
        if (actionMasked == WindowStylusInputPolicy.ACTION_HOVER_ENTER ||
            actionMasked == WindowStylusInputPolicy.ACTION_HOVER_MOVE ||
            actionMasked == WindowStylusInputPolicy.ACTION_HOVER_EXIT ||
            actionMasked == WindowStylusInputPolicy.ACTION_SCROLL
        ) return candidate
        if (actionMasked == 0 || contactDownTime != downTime || contactSource == 0) {
            contactDownTime = downTime
            contactSource = candidate
        }
        val result = contactSource
        if (actionMasked == WindowStylusInputPolicy.ACTION_UP ||
            actionMasked == WindowStylusInputPolicy.ACTION_CANCEL
        ) {
            contactDownTime = -1L
            contactSource = 0
        }
        return result
    }

    @Synchronized
    fun tryClaimScroll(eventTime: Long): Boolean {
        if (eventTime == lastScrollTime) return false
        lastScrollTime = eventTime
        return true
    }

    fun tryClaimHover(isStylus: Boolean, actionMasked: Int, eventTimeMs: Long, nativePen: Boolean = false): Boolean {
        val ref = if (isStylus) stylusHoverThrottle else mouseHoverThrottle
        while (true) {
            val prev = ref.get()
            if (WindowStylusInputPolicy.shouldDropThrottledHover(prev, actionMasked, eventTimeMs, if (isStylus && nativePen) 1L else 16L)) {
                return false
            }
            val next = WindowStylusInputPolicy.nextHoverThrottleState(prev, actionMasked, eventTimeMs)
            if (ref.compareAndSet(prev, next)) {
                return true
            }
        }
    }
}

internal object WindowStylusInputPolicy {
    const val ACTION_UP = 1
    const val ACTION_CANCEL = 3
    const val ACTION_HOVER_MOVE = 7
    const val ACTION_SCROLL = 8
    const val ACTION_HOVER_ENTER = 9
    const val ACTION_HOVER_EXIT = 10

    const val TOOL_TYPE_FINGER = 1
    const val TOOL_TYPE_STYLUS = 2
    const val TOOL_TYPE_MOUSE = 3
    const val TOOL_TYPE_ERASER = 4

    const val FLAG_CANCELED = 0x20

    const val SOURCE_TOUCHSCREEN = 0x1002
    const val SOURCE_MOUSE = 0x2002
    const val SOURCE_STYLUS = 0x4002

    private const val HOVER_MOVE_MIN_INTERVAL_MS = 16L

    /**
     * Never drops HOVER_ENTER or HOVER_EXIT merely because their timestamp equals a preceding
     * HOVER_MOVE; only drops rapid HOVER_MOVE events (< 16 ms) or identical duplicate frames.
     */
    fun shouldDropThrottledHover(
        prev: HoverThrottleState,
        actionMasked: Int,
        eventTimeMs: Long,
        minIntervalMs: Long = HOVER_MOVE_MIN_INTERVAL_MS,
    ): Boolean = when (actionMasked) {
        ACTION_HOVER_MOVE ->
            prev.moveEventTimeMs >= 0L && (eventTimeMs - prev.moveEventTimeMs) in 0L until minIntervalMs
        ACTION_HOVER_ENTER, ACTION_HOVER_EXIT ->
            prev.actionMasked == actionMasked && prev.eventTimeMs == eventTimeMs
        else -> false
    }

    fun nextHoverThrottleState(
        prev: HoverThrottleState,
        actionMasked: Int,
        eventTimeMs: Long,
    ): HoverThrottleState = if (actionMasked == ACTION_HOVER_MOVE) {
        HoverThrottleState(actionMasked = actionMasked, eventTimeMs = eventTimeMs, moveEventTimeMs = eventTimeMs)
    } else {
        HoverThrottleState(actionMasked = actionMasked, eventTimeMs = eventTimeMs,
            moveEventTimeMs = if (actionMasked == ACTION_HOVER_ENTER || actionMasked == ACTION_HOVER_EXIT) -1L else prev.moveEventTimeMs)
    }

    fun isStylusToolType(toolType: Int): Boolean =
        toolType == TOOL_TYPE_STYLUS || toolType == TOOL_TYPE_ERASER

    fun hasStylusTool(toolTypes: IntArray): Boolean = toolTypes.any(::isStylusToolType)

    /**
     * Preserves SOURCE_TOUCHSCREEN alongside SOURCE_STYLUS whenever any stylus or eraser
     * pointer is present so concurrent finger+stylus listeners accept both streams.
     */
    fun resolveMotionSource(isMouse: Boolean, toolTypes: IntArray): Int = when {
        isMouse -> SOURCE_MOUSE
        hasStylusTool(toolTypes) -> SOURCE_TOUCHSCREEN or SOURCE_STYLUS
        else -> SOURCE_TOUCHSCREEN
    }

    /** Preserve Android's contact source; synthesized hover retains the existing fallback. */
    fun resolveNativeContactCandidate(isMouse: Boolean, toolTypes: IntArray,
            rawSource: Int, isHover: Boolean, nativePen: Boolean): Int =
        if (!isMouse && (!isHover || nativePen) &&
            (rawSource == SOURCE_TOUCHSCREEN || rawSource == SOURCE_STYLUS)) rawSource
        else resolveMotionSource(isMouse, toolTypes)

    fun sanitizeForwardedMotionFlags(rawFlags: Int): Int = rawFlags and FLAG_CANCELED

    fun scaleTouchAxisForDisplay(
        rawAxis: Float,
        toolType: Int,
        actionMasked: Int,
        avgScale: Float,
    ): Float {
        if (actionMasked == ACTION_UP
            || actionMasked == ACTION_CANCEL
            || actionMasked == ACTION_SCROLL
            || actionMasked == ACTION_HOVER_MOVE
            || actionMasked == ACTION_HOVER_ENTER
            || actionMasked == ACTION_HOVER_EXIT
            || toolType == TOOL_TYPE_MOUSE
        ) {
            return 0f
        }
        if (!rawAxis.isFinite() || rawAxis <= 0f) {
            return 0f
        }
        val safeScale = if (avgScale.isFinite() && avgScale > 0f) avgScale else 1f
        return rawAxis * safeScale
    }
}
