package io.github.lengsukq.opaldesk.external

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.Window
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.DesktopRenderGrant
import io.github.lengsukq.opaldesk.DesktopSessionCoordinator
import io.github.lengsukq.opaldesk.DesktopSessionMode
import io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient
import io.github.lengsukq.opaldesk.input.MouseCrossing
import io.github.lengsukq.opaldesk.prefs.MousePointerPrefs
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.writeDesktopGrant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** Opt-in per wired desktop. No global listener for input events; the sole observer is our own windows. */
internal object MouseCrossingController {
    data class State(
        val selectedId: Int? = null,
        val displayId: Int? = null,
        val side: MonitorSide = MonitorSide.RIGHT,
        val layout: DisplayPairLayout = DisplayPairLayout.DEFAULT,
        val globalRequested: Boolean = false,
        val globalActive: Boolean = false,
        val globalUnavailable: Boolean = false,
        val failed: Boolean = false,
    )

    private val mutable = MutableStateFlow(State())
    val state = mutable.asStateFlow()
    @Volatile private var active: Session? = null

    fun eligible(device: InputDevice): Boolean =
        device.id > 0 && device.descriptor.isNotBlank() && MouseCrossing.dedicated(device.name,
            device.sources, device.keyboardType, device.isVirtual, device.isExternal)

    fun setSide(side: MonitorSide) {
        setLayout(state.value.layout.withSide(side))
    }

    fun setLayout(layout: DisplayPairLayout) {
        mutable.value = mutable.value.copy(side = layout.side, layout = layout)
        active?.apply {
            cancelDwell()
            policy = MouseCrossingPolicy(layout.side, layout)
            if (state.value.globalRequested) syncGlobal(true)
        }
    }

    fun setGlobalEnabled(enabled: Boolean) {
        mutable.value = mutable.value.copy(
            globalRequested = enabled,
            globalActive = if (enabled) mutable.value.globalActive else false,
            globalUnavailable = false,
        )
        active?.syncGlobal(enabled)
    }

    fun select(context: Context, device: InputDevice) {
        stop()
        val grant = DesktopSessionCoordinator.commandGrant()
        val ext = ExternalTrackpadBridge.ownershipFlow.value
        if (grant == null || !eligible(device) || !ext.session.isPhysicalActive
            || ext.session.isWirelessDisplay || ext.session.isRemoteCastDisplay) {
            mutable.value = mutable.value.copy(failed = true)
            return
        }
        val session = Session(context.applicationContext, grant, ext.epoch, ext.session.displayId, device.id, device.descriptor)
        active = session
        mutable.value = State(
            device.id,
            side = state.value.side,
            layout = state.value.layout,
            globalRequested = state.value.globalRequested,
        )
        if (!session.start()) stop(failed = true)
    }

    fun stop(failed: Boolean = false) {
        val session = active ?: return
        active = null
        mutable.value = State(
            side = state.value.side,
            layout = state.value.layout,
            globalRequested = state.value.globalRequested,
            failed = failed,
        )
        session.close()
    }

    fun observe(window: Window?, event: MotionEvent) {
        val session = active ?: return
        if (event.deviceId != session.id || event.actionMasked != MotionEvent.ACTION_HOVER_MOVE
            || event.source != InputDevice.SOURCE_MOUSE || event.pointerCount != 1
            || event.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE || event.buttonState != 0) {
            session.cancelDwell()
            return
        }
        val view = window?.peekDecorView() ?: return session.cancelDwell()
        session.hover(view, event)
    }

    fun cancelDwell() { active?.cancelDwell() }

    private class Session(
        context: Context, val grant: DesktopRenderGrant, val epoch: Long, val external: Int,
        val id: Int, val descriptor: String,
    ) : InputManager.InputDeviceListener, DisplayManager.DisplayListener {
        private val input = context.getSystemService(InputManager::class.java)
        private val displays = context.getSystemService(DisplayManager::class.java)
        private val hostSize = Point()
        private val outerSize = Point()
        private var observer: Job? = null
        private var dwell: Runnable? = null
        private var pending = true
        @Volatile private var gestureEpoch = 0L
        var policy = MouseCrossingPolicy(state.value.side, state.value.layout)

        private fun valid(): Boolean {
            val status = BridgeClient.statusFlow.value
            val lock = BetaPeripheralLockClient.state.value
            return active === this && epoch == ExternalTrackpadBridge.currentSessionEpoch()
                && DesktopSessionCoordinator.isCurrent(grant)
                && DesktopSessionCoordinator.current() == DesktopSessionMode.WIRED
                && status.connected && !status.hostScreenOff && !status.restartRequired
                && !MousePointerPrefs.config.value.precision && ExternalInputRescue.session.value == null
                && !lock.global && !lock.pending
        }

        @Suppress("DEPRECATION")
        private fun size(displayId: Int, out: Point): Boolean {
            val display = displays?.getDisplay(displayId) ?: return false
            if (!display.isValid || display.state != android.view.Display.STATE_ON) return false
            display.getRealSize(out)
            return out.x > 0 && out.y > 0
        }

        fun start(): Boolean {
            if (!valid() || input == null || displays == null || !size(0, hostSize) || !size(external, outerSize)) return false
            try {
                input.registerInputDeviceListener(this, BridgeClient.mainHandler)
                displays.registerDisplayListener(this, BridgeClient.mainHandler)
            } catch (_: RuntimeException) { return false }
            observer = CoroutineScope(Dispatchers.Main.immediate).launch {
                merge(ExternalTrackpadBridge.ownershipFlow, BridgeClient.statusFlow, BridgeClient.remoteStatusFlow,
                    BetaPeripheralLockClient.state, MousePointerPrefs.config, ExternalInputRescue.session).collect {
                    if (active === this@Session && !valid()) stop()
                }
            }
            send(MouseCrossing.VERIFY)
            return true
        }

        override fun onInputDeviceRemoved(deviceId: Int) { if (active === this && id == deviceId) stop() }
        override fun onInputDeviceAdded(deviceId: Int) {
            if (active === this && id != deviceId && input?.getInputDevice(deviceId)?.descriptor == descriptor) stop()
        }
        override fun onInputDeviceChanged(deviceId: Int) {
            if (active !== this || id != deviceId) return
            val live = input?.getInputDevice(id)
            if (live == null || live.descriptor != descriptor || !eligible(live)) stop()
        }
        override fun onDisplayAdded(displayId: Int) {
            if (active !== this) return
            cancelDwell()
            if (!pending) send(MouseCrossing.VERIFY, state.value.displayId)
        }
        override fun onDisplayRemoved(displayId: Int) {
            if (active === this && (displayId == external || displayId == 0)) stop()
        }
        override fun onDisplayChanged(displayId: Int) {
            if (active !== this || displayId != 0 && displayId != external) return
            val updated = Point()
            if (!size(displayId, updated)) return stop()
            val previous = if (displayId == 0) hostSize else outerSize
            if (updated != previous) {
                cancelDwell()
                previous.set(updated.x, updated.y)
                if (state.value.globalRequested) syncGlobal(true)
            }
        }

        fun syncGlobal(enable: Boolean) {
            val geometry = if (enable && hostSize.x >= 100 && outerSize.x >= 100) {
                DisplayPairLayoutPolicy.resolve(hostSize.x, hostSize.y, outerSize.x, outerSize.y, state.value.layout)
            } else null
            BridgeClient.desktopControlExec.execute {
                if (!DesktopSessionCoordinator.isCurrent(grant)) return@execute
                val ok = if (enable && geometry != null && active === this && valid()) {
                    BridgeClient.transact(grant.daemon, BridgeProtocol.Tx.MOUSE_CROSSING_GLOBAL, false, { p ->
                        p.writeDesktopGrant(grant)
                        p.writeInt(1)
                        p.writeInt(external)
                        p.writeInt(id)
                        p.writeString(descriptor)
                        p.writeInt(geometry.side.ordinal)
                        p.writeInt(geometry.hostRect.width)
                        p.writeInt(geometry.hostRect.height)
                        p.writeInt(geometry.externalRect.width)
                        p.writeInt(geometry.externalRect.height)
                        p.writeInt(geometry.effectiveOffsetPx)
                    }) { it.dataAvail() >= 4 && it.readInt() == 1 } ?: false
                } else {
                    BridgeClient.transact(grant.daemon, BridgeProtocol.Tx.MOUSE_CROSSING_GLOBAL, false, { p ->
                        p.writeDesktopGrant(grant)
                        p.writeInt(0)
                        p.writeInt(external)
                        p.writeInt(id)
                        p.writeString(descriptor)
                        p.writeInt(0); p.writeInt(0); p.writeInt(0); p.writeInt(0); p.writeInt(0); p.writeInt(0)
                    }) { true }
                    false
                }
                BridgeClient.mainHandler.post {
                    if (active === this) {
                        mutable.value = state.value.copy(
                            globalActive = enable && ok,
                            globalUnavailable = enable && !ok,
                        )
                    }
                }
            }
        }

        fun cancelDwell() {
            gestureEpoch++
            dwell?.let { BridgeClient.mainHandler.removeCallbacks(it) }
            dwell = null
            policy.cancel()
        }

        fun hover(view: View, event: MotionEvent) {
            if (pending) return
            val source = state.value.displayId ?: return
            if (view.display?.displayId != source) return cancelDwell()
            val bounds = if (source == 0) hostSize else outerSize
            val other = if (source == 0) outerSize else hostSize
            if (!policy.hover(source == 0, bounds.x, bounds.y, event.rawX, event.rawY, event.eventTime, other.x, other.y)) return
            dwell?.let { BridgeClient.mainHandler.removeCallbacks(it) }
            val task = Runnable {
                dwell = null
                if (active !== this || !view.isAttachedToWindow || !view.isShown || view.display?.displayId != source
                    || !policy.commit(SystemClock.uptimeMillis())) return@Runnable cancelDwell()
                if (!valid()) return@Runnable stop()
                send(source, if (source == 0) external else 0)
            }
            dwell = task
            BridgeClient.mainHandler.postDelayed(task, MouseCrossingPolicy.DWELL_MS)
        }

        /** Only a completed edge gesture reaches the serialized control channel, never individual samples. */
        private fun send(source: Int, expected: Int? = null) {
            pending = true
            val gesture = gestureEpoch
            BridgeClient.desktopControlExec.execute {
                if (active !== this || !valid()) {
                    BridgeClient.mainHandler.post { if (active === this) stop() }
                    return@execute
                }
                // A button press or a direction change while the control queue was busy cancels the transfer.
                if (source >= 0 && gesture != gestureEpoch) {
                    BridgeClient.mainHandler.post { if (active === this) pending = false }
                    return@execute
                }
                val target = transact(source)
                BridgeClient.mainHandler.post {
                    if (active !== this) return@post
                    if (!valid()) return@post stop()
                    if ((target != 0 && target != external) || (expected != null && target != expected))
                        return@post stop(failed = true)
                    if (source >= 0) {
                        // Android updates associatedDisplayId asynchronously. Do not show success until readback.
                        BridgeClient.mainHandler.postDelayed({
                            if (active === this) send(MouseCrossing.VERIFY, expected)
                        }, 260L)
                    } else {
                        mutable.value = state.value.copy(displayId = target)
                        pending = false
                        if (state.value.globalRequested) syncGlobal(true)
                    }
                }
            }
        }

        private fun transact(source: Int): Int {
            if (!DesktopSessionCoordinator.isCurrent(grant)) return -1
            return BridgeClient.transact(grant.daemon, BridgeProtocol.Tx.MOUSE_CROSSING, false, { p ->
                p.writeDesktopGrant(grant)
                p.writeInt(external)
                p.writeInt(id)
                p.writeInt(source)
                p.writeString(descriptor)
            }) { if (it.dataAvail() >= 4) it.readInt() - 1 else -1 } ?: -1
        }

        fun close() {
            cancelDwell()
            observer?.cancel()
            runCatching { input?.unregisterInputDeviceListener(this) }
            runCatching { displays?.unregisterDisplayListener(this) }
            BridgeClient.desktopControlExec.execute {
                if (DesktopSessionCoordinator.isCurrent(grant)) {
                    BridgeClient.transact(grant.daemon, BridgeProtocol.Tx.MOUSE_CROSSING_GLOBAL, false, { p ->
                        p.writeDesktopGrant(grant)
                        p.writeInt(0)
                        p.writeInt(external)
                        p.writeInt(id)
                        p.writeString(descriptor)
                        p.writeInt(0); p.writeInt(0); p.writeInt(0); p.writeInt(0); p.writeInt(0); p.writeInt(0)
                    }) { true }
                }
                transact(MouseCrossing.CLEAR)
            }
        }
    }
}
