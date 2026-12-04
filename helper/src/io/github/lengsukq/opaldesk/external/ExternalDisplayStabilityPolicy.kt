package io.github.lengsukq.opaldesk.external

import android.os.SystemClock

/**
 * Pure JVM-testable stability policy and churn detector for wired external displays.
 *
 * <p>Protects devices whose OEM desktop subsystem exposes a {@code FLAG_PRESENTATION} secondary
 * display with vendor-extended display-group flags (e.g. {@code 0x3001cb}) or tears down and
 * re-enumerates external displays immediately after {@code DIRECT_EXTENDED} Activity launch.
 * Falling back to standard AOSP {@link android.app.Presentation} on Display 0 keeps those
 * devices stable without disabling {@code DIRECT_EXTENDED} on clean AOSP/Pixel monitors.
 */
internal class ExternalDisplayStabilityTracker(
    private val clockMs: () -> Long = { SystemClock.uptimeMillis() },
    private val flapWindowMs: Long = DIRECT_FLAP_WINDOW_MS,
) {
    companion object {
        const val DIRECT_FLAP_WINDOW_MS = 15_000L
        const val WIRED_DISPLAY_SETTLE_DEBOUNCE_MS = 350L

        private const val FLAG_PRIVATE = ExternalDisplayPolicy.FLAG_PRIVATE
        private const val FLAG_PRESENTATION = ExternalDisplayPolicy.FLAG_PRESENTATION
        private const val FLAG_OWN_DISPLAY_GROUP = 1 shl 8
        private const val VENDOR_EXTENDED_FLAGS_MASK = -0x100000 // bits 20..31 outside AOSP Display flags

        /**
         * Returns {@code true} when [displayFlags] combines public {@code FLAG_PRESENTATION} with
         * {@code FLAG_OWN_DISPLAY_GROUP} and vendor-private bits outside standard AOSP display flags,
         * indicating an OEM-managed desktop display group where standard {@code Presentation} is safer
         * than injecting a shell-launched Activity directly onto the display.
         */
        fun hasVendorManagedDesktopGroupFlags(displayFlags: Int): Boolean {
            if ((displayFlags and (FLAG_PRIVATE or FLAG_PRESENTATION)) != FLAG_PRESENTATION) {
                return false
            }
            return (displayFlags and FLAG_OWN_DISPLAY_GROUP) != 0 &&
                (displayFlags and VENDOR_EXTENDED_FLAGS_MASK) != 0
        }

        fun shouldPreferPresentationMode(
            transport: ExternalDisplayTransport,
            projectionModePref: Int,
            isPresentationCapable: Boolean,
            displayFlags: Int,
            churnLatched: Boolean,
        ): Boolean {
            if (!isPresentationCapable) return false
            if (ExternalDisplayPolicy.shouldPreferPresentationMode(
                    transport = transport,
                    projectionModePref = projectionModePref,
                    isPresentationCapable = isPresentationCapable,
                )
            ) {
                return true
            }
            if (transport != ExternalDisplayTransport.WIRED) return false
            return churnLatched || hasVendorManagedDesktopGroupFlags(displayFlags)
        }
    }

    private var activeDirectDisplayId: Int = -1
    private var activeDirectStartedAtMs: Long = -1L
    private var presentationFallbackLatched: Boolean = false

    @Synchronized
    fun onDirectExtendedStarted(displayId: Int) {
        if (displayId <= ExternalDisplayPolicy.DEFAULT_DISPLAY_ID) return
        activeDirectDisplayId = displayId
        activeDirectStartedAtMs = clockMs()
    }

    @Synchronized
    fun onExternalDisplayRemoved(displayId: Int): Boolean {
        if (displayId <= ExternalDisplayPolicy.DEFAULT_DISPLAY_ID || displayId != activeDirectDisplayId) {
            return false
        }
        val elapsed = clockMs() - activeDirectStartedAtMs
        activeDirectDisplayId = -1
        activeDirectStartedAtMs = -1L
        if (elapsed in 0L..flapWindowMs) {
            presentationFallbackLatched = true
            return true
        }
        return false
    }

    @Synchronized
    fun onDirectExtendedEndedNormally(displayId: Int) {
        if (displayId == activeDirectDisplayId) {
            activeDirectDisplayId = -1
            activeDirectStartedAtMs = -1L
        }
    }

    @Synchronized
    fun isPresentationFallbackLatched(): Boolean = presentationFallbackLatched

    @Synchronized
    fun shouldPreferPresentation(
        transport: ExternalDisplayTransport,
        projectionModePref: Int,
        isPresentationCapable: Boolean,
        displayFlags: Int,
    ): Boolean = shouldPreferPresentationMode(
        transport = transport,
        projectionModePref = projectionModePref,
        isPresentationCapable = isPresentationCapable,
        displayFlags = displayFlags,
        churnLatched = presentationFallbackLatched,
    )

    @Synchronized
    fun reset() {
        activeDirectDisplayId = -1
        activeDirectStartedAtMs = -1L
        presentationFallbackLatched = false
    }
}
