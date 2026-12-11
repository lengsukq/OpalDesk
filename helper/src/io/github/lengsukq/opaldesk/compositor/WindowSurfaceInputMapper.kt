package io.github.lengsukq.opaldesk.compositor

import android.graphics.Matrix
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.injectNativeWindowMotionOneway
import io.github.lengsukq.opaldesk.input.InputBindingRule
import io.github.lengsukq.opaldesk.input.LocalInputBindingExecutor
import io.github.lengsukq.opaldesk.input.extractMouseButtonCode
import io.github.lengsukq.opaldesk.input.findMatchingMouseBinding
import io.github.lengsukq.opaldesk.input.normalizeAndroidMetaState
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.CompositorWindow

/**
 * Intercepts Compose [PointerEventType.Scroll] and unpressed mouse/stylus hover directly:
 * `AndroidComposeView` intercepts `GenericMotionEvent` (`ACTION_SCROLL` & `ACTION_HOVER_MOVE`)
 * into Compose `PointerInput` rather than `AndroidView.onGenericMotionListener` whenever
 * ancestor `pointerInput` modifiers exist. Forwarding hover here keeps the VirtualDisplay
 * cursor and stylus hover state synchronized before press transitions.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun Modifier.windowSurfaceHoverAndScrollInput(
    windowId: Int,
    getCurrentWindow: () -> CompositorWindow,
    getCurrentHeaderPx: () -> Int,
    getCurrentCropTopPx: () -> Int,
    hoverInputState: WindowHoverInputState,
    visualGeometry: WindowVisualGeometryRegistry?,
): Modifier = pointerInput(windowId, "mouse_hover_and_scroll") {
    awaitPointerEventScope {
        while (true) {
            val ev = awaitPointerEvent(PointerEventPass.Initial)
            val original = ev.motionEvent
            // Compose-only derived hover/scroll must not synthesize physical events in System mode.
            if (strictSystemInput() && ((original == null && !remoteCastInputDesktop()) ||
                    (original != null && isNativeGeneric(original.actionMasked) &&
                        (motionTransport(original) == WindowMotionTransport.BLOCKED ||
                            (nativeMotionEligible(original) && original.pointerCount != 1))))) continue
            val rawGeneric = original != null && original.pointerCount == 1 &&
                isNativeGeneric(original.actionMasked) && nativeMotionEligible(original)
            val change = (if (rawGeneric) {
                // The Android event is authoritative; Compose's derived delta/type may be empty.
                ev.changes.firstOrNull()
            } else if (ev.type == PointerEventType.Scroll) {
                ev.changes.firstOrNull { it.scrollDelta.x != 0f || it.scrollDelta.y != 0f }
            } else {
                ev.changes.firstOrNull {
                    (it.type == PointerType.Mouse || it.type == PointerType.Stylus || it.type == PointerType.Eraser) &&
                        !it.pressed && !it.previousPressed
                }
            }) ?: continue
            // Compose pointerInput may consume generic events before the AndroidView
            // listener sees them. Use its original MotionEvent when available.
            if (original != null && rawGeneric) {
                val win = getCurrentWindow()
                val localX = change.position.x
                val localY = (if (win.isFullscreen) 0 else getCurrentHeaderPx()) + change.position.y
                val occluded = original.actionMasked != MotionEvent.ACTION_HOVER_EXIT &&
                    visualGeometry.isWindowPointOccluded(win, localX, localY, BridgeClient.sceneFlow.value.visibleWindows,
                        if (win.isFullscreen) 0 else getCurrentHeaderPx())
                if (!occluded && win.isLive && win.displayId > 0 && size.width > 1 && size.height > 1) {
                    if (hoverInputState.claimNativeGeneric(original, 0)) {
                        val local = MotionEvent.obtain(original)
                        try {
                            local.offsetLocation(change.position.x - local.x, change.position.y - local.y)
                            BridgeClient.injectNativeWindowMotionOneway(win, local, size.width, size.height, getCurrentCropTopPx())
                        } finally { local.recycle() }
                    }
                    if (original.actionMasked == MotionEvent.ACTION_SCROLL) change.consume()
                }
                continue
            }
            if (ev.type == PointerEventType.Scroll) {
                val delta = change.scrollDelta
                val vScroll = -delta.y
                val hScroll = delta.x
                if (vScroll != 0f || hScroll != 0f) {
                    val win = getCurrentWindow()
                    val localX = change.position.x
                    val localY = (if (win.isFullscreen) 0 else getCurrentHeaderPx()) + change.position.y
                    val occluded = visualGeometry.isWindowPointOccluded(
                        target = win,
                        localX = localX,
                        localY = localY,
                        visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                        contentHeaderPx = if (win.isFullscreen) 0 else getCurrentHeaderPx(),
                    )
                    if (!occluded && win.isLive && win.displayId > 0 &&
                        hoverInputState.tryClaimScroll(change.uptimeMillis)) {
                        change.consume()
                        val mappedX = CompositorGeometry.mapViewToDisplayCoord(
                            change.position.x,
                            size.width,
                            win.contentWidth.coerceAtLeast(2),
                        )
                        val mappedY = mapViewYToDisplayY(
                            change.position.y,
                            size.height,
                            win.contentHeight.coerceAtLeast(2),
                            getCurrentCropTopPx(),
                        )
                        WindowSmoothScrollDispatcher.enqueue(
                            windowId = win.windowId,
                            mappedX = mappedX,
                            mappedY = mappedY,
                            rawH = hScroll,
                            rawV = vScroll,
                        )
                    }
                }
            } else {
                val isStylusOrEraser = change.type == PointerType.Stylus || change.type == PointerType.Eraser
                if ((change.type == PointerType.Mouse || isStylusOrEraser) &&
                    !change.pressed &&
                    !change.previousPressed &&
                    (ev.type == PointerEventType.Move ||
                        ev.type == PointerEventType.Enter ||
                        ev.type == PointerEventType.Exit)
                ) {
                    val win = getCurrentWindow()
                    if (win.isLive && win.displayId > 0 && size.width > 0 && size.height > 0) {
                        val localX = change.position.x
                        val localY = (if (win.isFullscreen) 0 else getCurrentHeaderPx()) + change.position.y
                        val occluded = ev.type != PointerEventType.Exit && visualGeometry.isWindowPointOccluded(
                            target = win,
                            localX = localX,
                            localY = localY,
                            visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                            contentHeaderPx = if (win.isFullscreen) 0 else getCurrentHeaderPx(),
                        )
                        val hoverAction = when (ev.type) {
                            PointerEventType.Enter -> MotionEvent.ACTION_HOVER_ENTER
                            PointerEventType.Exit -> MotionEvent.ACTION_HOVER_EXIT
                            else -> MotionEvent.ACTION_HOVER_MOVE
                        }
                        val evtTime = change.uptimeMillis.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
                        if (!occluded && hoverInputState.tryClaimHover(isStylusOrEraser, hoverAction, evtTime, nativePenRoutingEnabled())) {
                            val mappedX = CompositorGeometry.mapViewToDisplayCoord(
                                change.position.x,
                                size.width,
                                win.contentWidth.coerceAtLeast(2),
                            )
                            val mappedY = mapViewYToDisplayY(
                                change.position.y,
                                size.height,
                                win.contentHeight.coerceAtLeast(2),
                                getCurrentCropTopPx(),
                            )
                            val toolType = when (change.type) {
                                PointerType.Eraser -> MotionEvent.TOOL_TYPE_ERASER
                                PointerType.Stylus -> MotionEvent.TOOL_TYPE_STYLUS
                                else -> MotionEvent.TOOL_TYPE_MOUSE
                            }
                            val toolTypes = intArrayOf(toolType)
                            if (isStylusOrEraser) {
                                if (hoverAction == MotionEvent.ACTION_HOVER_EXIT) {
                                    hoverInputState.activeStylusHover.set(null)
                                } else {
                                    hoverInputState.activeStylusHover.set(
                                        StylusHoverSnapshot(0, toolType, mappedX, mappedY, evtTime),
                                    )
                                }
                            }
                            BridgeClient.injectWindowMotionOneway(
                                windowId = win.windowId,
                                action = hoverAction,
                                downTime = evtTime,
                                eventTime = evtTime,
                                source = WindowStylusInputPolicy.resolveMotionSource(
                                    isMouse = change.type == PointerType.Mouse,
                                    toolTypes = toolTypes,
                                ),
                                buttonState = 0,
                                actionButton = 0,
                                hScroll = 0f,
                                vScroll = 0f,
                                pointerIds = intArrayOf(0),
                                toolTypes = toolTypes,
                                xs = floatArrayOf(mappedX),
                                ys = floatArrayOf(mappedY),
                                pressures = floatArrayOf(0f),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun strictSystemInput(): Boolean =
    BridgeClient.statusFlow.value.inputBackendMode == BridgeProtocol.InputBackend.SYSTEM

internal fun remoteCastInputDesktop(): Boolean =
    io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge.sessionFlow.value.isRemoteCastDisplay

private fun isRemoteProtocolMotion(ev: MotionEvent): Boolean =
    isRemoteProtocolInput(remoteCastInputDesktop(), ev.deviceId, ev.device?.isVirtual == true)

private fun motionTransport(ev: MotionEvent): WindowMotionTransport = selectWindowMotionTransport(
    strictSystem = strictSystemInput(),
    synthetic = io.github.lengsukq.opaldesk.external.AirMouseDispatchScope.active ||
        ev.deviceId == 0 || isRemoteProtocolMotion(ev),
    nativeEligible = nativeMotionEligible(ev),
)

internal fun isMouseMotionEvent(ev: MotionEvent): Boolean =
    !(ev.pointerCount > 0 && WindowStylusInputPolicy.isStylusToolType(ev.getToolType(0))) &&
        ((ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE))

private fun nativePenRoutingEnabled(): Boolean =
    io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.state.value.enabled

private fun isNativeGeneric(action: Int): Boolean =
    action == MotionEvent.ACTION_SCROLL || action == MotionEvent.ACTION_HOVER_ENTER ||
        action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_HOVER_EXIT

private fun WindowHoverInputState.claimNativeGeneric(event: MotionEvent, observer: Int): Boolean {
    // Do not coalesce wheel ticks merely because they share a millisecond timestamp.
    val payload = 31 * event.getAxisValue(MotionEvent.AXIS_VSCROLL).toRawBits() +
        event.getAxisValue(MotionEvent.AXIS_HSCROLL).toRawBits()
    return claimRawGeneric(event.actionMasked, event.eventTime, event.deviceId, observer, payload)
}

private fun nativeMotionEligible(ev: MotionEvent): Boolean {
    val status = BridgeClient.statusFlow.value
    if (!status.connected || !status.nativeMotionPassthrough || status.restartRequired ||
        status.inputBackendMode == BridgeProtocol.InputBackend.UHID ||
        status.injectStatus == BridgeProtocol.InputBackend.STATUS_UHID ||
        isRemoteProtocolMotion(ev) ||
        io.github.lengsukq.opaldesk.external.AirMouseDispatchScope.active ||
        ev.pointerCount !in 1..32 || ev.historySize > 256 ||
        ev.source and InputDevice.SOURCE_CLASS_POINTER == 0) return false
    if (isMouseMotionEvent(ev)) {
        // Local generated trackpad events have deviceId=0 and do not contain native button edges.
        // AOSP injected remote events normally have VIRTUAL_KEYBOARD_ID (-1).
        return (strictSystemInput() || !status.mouseTouchCompatibility) && ev.deviceId != 0
    }
    if (WindowStylusInputPolicy.isStylusToolType(ev.getToolType(0))) return true
    return ev.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
}

internal fun applyTopCropTransform(view: FixedBufferTextureView, cropTopDisplayPx: Int, contentH: Int) {
    val viewH = view.height
    if (cropTopDisplayPx <= 0 || contentH <= 2 || viewH <= 0 || cropTopDisplayPx >= contentH - 2) {
        if (view.hasCustomTopCropTransform) {
            view.hasCustomTopCropTransform = false
            view.lastAppliedCropPx = 0
            view.lastAppliedCropContentH = 0
            view.lastAppliedCropViewH = 0
            view.setTransform(null)
        }
        return
    }
    if (view.hasCustomTopCropTransform &&
        view.lastAppliedCropPx == cropTopDisplayPx &&
        view.lastAppliedCropContentH == contentH &&
        view.lastAppliedCropViewH == viewH
    ) {
        return
    }
    val cropRatio = cropTopDisplayPx.toFloat() / contentH.toFloat()
    val scaleY = 1f / (1f - cropRatio)
    val matrix = Matrix().apply {
        setScale(1f, scaleY)
        postTranslate(0f, -cropRatio * viewH * scaleY)
    }
    view.hasCustomTopCropTransform = true
    view.lastAppliedCropPx = cropTopDisplayPx
    view.lastAppliedCropContentH = contentH
    view.lastAppliedCropViewH = viewH
    view.setTransform(matrix)
}

internal fun mapViewYToDisplayY(viewY: Float, viewH: Int, contentH: Int, cropTopDisplayPx: Int): Float {
    return io.github.lengsukq.opaldesk.input.RectInputMatrix.mapCroppedY(viewY, viewH, contentH, cropTopDisplayPx)
}

internal fun handleGenericMotionForWindow(
    viewW: Int,
    viewH: Int,
    ev: MotionEvent?,
    win: CompositorWindow,
    headerHeightPx: Int,
    cropTopDisplayPx: Int,
    hoverInputState: WindowHoverInputState,
    onFocusRequested: () -> Unit,
    visualGeometry: WindowVisualGeometryRegistry? = null,
): Boolean {
    if (ev == null || viewW <= 0 || viewH <= 0) return false
    val masked = ev.actionMasked
    if (masked == MotionEvent.ACTION_BUTTON_PRESS || masked == MotionEvent.ACTION_BUTTON_RELEASE) {
        val localX = ev.x
        val localY = (if (win.isFullscreen) 0 else headerHeightPx) + ev.y
        if (visualGeometry.isWindowPointOccluded(
                target = win,
                localX = localX,
                localY = localY,
                visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                contentHeaderPx = if (win.isFullscreen) 0 else headerHeightPx,
            )
        ) {
            return false
        }
        if (masked == MotionEvent.ACTION_BUTTON_PRESS) {
            val btnCode = extractMouseButtonCode(ev.actionButton, ev.buttonState)
            // Primary DOWN is already focused by the daemon before injection. A second
            // asynchronous focus operation here can reorder the Compose hit path.
            if (!win.focused && btnCode != MotionEvent.BUTTON_PRIMARY) onFocusRequested()
            if (btnCode > 0 && btnCode != MotionEvent.BUTTON_PRIMARY) {
                val matched = findMatchingMouseBinding(
                    rules = BridgeClient.inputBindingsFlow.value,
                    buttonCode = btnCode,
                    androidMetaState = ev.metaState,
                )
                if (matched != null) {
                    LocalInputBindingExecutor.execute(
                        actionId = matched.actionId,
                        targetWindow = win,
                        triggerType = InputBindingRule.TRIGGER_MOUSE,
                        code = btnCode,
                        metaMask = normalizeAndroidMetaState(ev.metaState),
                    )
                    return true
                }
            }
        }
        if (nativeMotionEligible(ev) && win.isLive && win.displayId > 0 &&
            ev.actionButton != 0 && viewW > 1 && viewH > 1) {
            val bound = ev.actionButton != MotionEvent.BUTTON_PRIMARY &&
                findMatchingMouseBinding(BridgeClient.inputBindingsFlow.value, ev.actionButton, ev.metaState) != null
            if (!bound) BridgeClient.injectNativeWindowMotionOneway(win, ev, viewW, viewH, cropTopDisplayPx)
            return true
        }
        // Reconstructed compatibility path owns its own supplementary edges.
        return strictSystemInput() || isMouseMotionEvent(ev)
    }
    if (masked == MotionEvent.ACTION_HOVER_ENTER ||
        masked == MotionEvent.ACTION_HOVER_MOVE ||
        masked == MotionEvent.ACTION_HOVER_EXIT
    ) {
        val tool0 = if (ev.pointerCount > 0) ev.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        val isStylusOrEraser = WindowStylusInputPolicy.isStylusToolType(tool0)
        if (!nativeMotionEligible(ev) &&
            !hoverInputState.tryClaimHover(isStylusOrEraser, masked, ev.eventTime, nativePenRoutingEnabled())) {
            return true
        }
        return forwardMotionEventToWindow(
            viewW, viewH, ev, win, headerHeightPx, cropTopDisplayPx, onFocusRequested, hoverInputState, visualGeometry,
        )
    }
    if (masked == MotionEvent.ACTION_SCROLL) {
        return forwardMotionEventToWindow(
            viewW, viewH, ev, win, headerHeightPx, cropTopDisplayPx, onFocusRequested, hoverInputState, visualGeometry,
        )
    }
    return false
}

internal fun flushStylusHoverExitIfActive(
    win: CompositorWindow,
    hoverInputState: WindowHoverInputState?,
    eventTimeMs: Long = SystemClock.uptimeMillis(),
) {
    val snapshot = hoverInputState?.activeStylusHover?.getAndSet(null) ?: return
    if (!win.isLive || win.displayId <= 0) return
    val exitTime = eventTimeMs.coerceAtLeast(snapshot.eventTimeMs)
    hoverInputState.tryClaimHover(isStylus = true, actionMasked = MotionEvent.ACTION_HOVER_EXIT, eventTimeMs = exitTime)
    val toolTypes = intArrayOf(snapshot.toolType)
    BridgeClient.injectWindowMotionOneway(
        windowId = win.windowId,
        action = MotionEvent.ACTION_HOVER_EXIT,
        downTime = exitTime,
        eventTime = exitTime,
        source = WindowStylusInputPolicy.resolveMotionSource(isMouse = false, toolTypes = toolTypes),
        buttonState = 0,
        actionButton = 0,
        hScroll = 0f,
        vScroll = 0f,
        pointerIds = intArrayOf(snapshot.pointerId),
        toolTypes = toolTypes,
        xs = floatArrayOf(snapshot.mappedX),
        ys = floatArrayOf(snapshot.mappedY),
        pressures = floatArrayOf(0f),
    )
}

internal fun forwardMotionEventToWindow(
    viewW: Int,
    viewH: Int,
    ev: MotionEvent?,
    win: CompositorWindow,
    headerHeightPx: Int,
    cropTopDisplayPx: Int,
    onFocusRequested: () -> Unit,
    hoverInputState: WindowHoverInputState? = null,
    visualGeometry: WindowVisualGeometryRegistry? = null,
): Boolean {
    if (ev == null || viewW <= 0 || viewH <= 0) return false
    val masked = ev.actionMasked
    val localX = ev.x
    val localY = (if (win.isFullscreen) 0 else headerHeightPx) + ev.y
    // Geometric Z-order occlusion guard: never accept clicks/hovers underneath a higher-Z floating window
    if (masked == MotionEvent.ACTION_DOWN ||
        masked == MotionEvent.ACTION_HOVER_ENTER ||
        masked == MotionEvent.ACTION_HOVER_MOVE ||
        masked == MotionEvent.ACTION_SCROLL
    ) {
        if (visualGeometry.isWindowPointOccluded(
                target = win,
                localX = localX,
                localY = localY,
                visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                contentHeaderPx = if (win.isFullscreen) 0 else headerHeightPx,
            )
        ) {
            return false
        }
    }
    if (isMouseMotionEvent(ev) && !io.github.lengsukq.opaldesk.external.AirMouseDispatchScope.secondary) {
        val nonPrimaryButtons = ev.buttonState and MotionEvent.BUTTON_PRIMARY.inv()
        if (nonPrimaryButtons != 0 &&
            (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_POINTER_DOWN)
        ) {
            val matched = findMatchingMouseBinding(
                rules = BridgeClient.inputBindingsFlow.value,
                buttonCode = nonPrimaryButtons,
                androidMetaState = ev.metaState,
            )
            if (matched != null) {
                // Suppress raw app injection; ACTION_BUTTON_PRESS dispatches the bound action cleanly.
                return true
            }
        }
    }
    if (masked == MotionEvent.ACTION_DOWN) {
        WindowSmoothScrollDispatcher.cancelWindow(win.windowId)
    }
    if (!win.isLive || win.displayId <= 0) {
        if (!win.focused && masked == MotionEvent.ACTION_DOWN) {
            onFocusRequested()
        }
        return true
    }

    // Retain the actual MotionEvent rather than flattening its pointer/axis/history data.
    // Reconstructed events are selected for synthetic trackpads, remote protocol input,
    // explicit touch compatibility and an already-active UHID backend.
    val candidate = motionTransport(ev)
    val transport = if (isNativeGeneric(masked)) candidate
        else hoverInputState?.selectContactTransport(masked, ev.downTime, candidate, strictSystemInput())
            ?: if (strictSystemInput()) candidate else WindowMotionTransport.COMPATIBILITY
    if (transport == WindowMotionTransport.BLOCKED) return true
    if (transport == WindowMotionTransport.NATIVE) {
        if (viewW <= 1 || viewH <= 1) return true
        if (!isNativeGeneric(masked) || hoverInputState == null ||
            hoverInputState.claimNativeGeneric(ev, 1)) {
            if (masked == MotionEvent.ACTION_DOWN) hoverInputState?.activeStylusHover?.set(null)
            BridgeClient.injectNativeWindowMotionOneway(win, ev, viewW, viewH, cropTopDisplayPx)
        }
        return true
    }

    val count = ev.pointerCount.coerceIn(1, 10)
    val ids = IntArray(count)
    val toolTypes = IntArray(count)
    val xs = FloatArray(count)
    val ys = FloatArray(count)
    val pressures = FloatArray(count)
    val touchMajors = FloatArray(count)
    val touchMinors = FloatArray(count)

    val cw = win.contentWidth.coerceAtLeast(2)
    val ch = win.contentHeight.coerceAtLeast(2)
    val visibleHeight = if (cropTopDisplayPx in 1 until (ch - 2)) ch - cropTopDisplayPx else ch
    val avgScale = ((cw.toFloat() / viewW.coerceAtLeast(1).toFloat()) +
        (visibleHeight.toFloat() / viewH.coerceAtLeast(1).toFloat())) * 0.5f
    for (i in 0 until count) {
        ids[i] = ev.getPointerId(i)
        val tt = ev.getToolType(i)
        toolTypes[i] = tt
        xs[i] = CompositorGeometry.mapViewToDisplayCoord(ev.getX(i), viewW, cw)
        ys[i] = mapViewYToDisplayY(ev.getY(i), viewH, ch, cropTopDisplayPx)
        pressures[i] = ev.getPressure(i)
        touchMajors[i] = WindowStylusInputPolicy.scaleTouchAxisForDisplay(
            ev.getTouchMajor(i), tt, masked, avgScale,
        )
        touchMinors[i] = WindowStylusInputPolicy.scaleTouchAxisForDisplay(
            ev.getTouchMinor(i), tt, masked, avgScale,
        )
    }

    val isMouse = isMouseMotionEvent(ev)
    val hasStylus = WindowStylusInputPolicy.hasStylusTool(toolTypes)
    if ((masked == MotionEvent.ACTION_HOVER_ENTER || masked == MotionEvent.ACTION_HOVER_MOVE) && hasStylus) {
        hoverInputState?.activeStylusHover?.set(
            StylusHoverSnapshot(ids[0], toolTypes[0], xs[0], ys[0], ev.eventTime),
        )
    } else if (masked == MotionEvent.ACTION_HOVER_EXIT && hasStylus) {
        hoverInputState?.activeStylusHover?.set(null)
    } else if (masked == MotionEvent.ACTION_DOWN) {
        if (hasStylus) {
            hoverInputState?.activeStylusHover?.set(null)
        } else if (!isMouse) {
            flushStylusHoverExitIfActive(win, hoverInputState, ev.eventTime)
        }
    }
    // Keep the native stream identity stable when an additional finger or pen
    // enters an existing gesture. Reclassifying MOVE/POINTER_UP can cancel it.
    val isHover = masked == MotionEvent.ACTION_HOVER_ENTER ||
        masked == MotionEvent.ACTION_HOVER_MOVE || masked == MotionEvent.ACTION_HOVER_EXIT
    val nativePen = hasStylus && nativePenRoutingEnabled()
    val candidateSource = WindowStylusInputPolicy.resolveNativeContactCandidate(
        isMouse, toolTypes, ev.source, isHover, nativePen,
    )
    // Track contact identity even before a pen joins a finger gesture. Mouse input and
    // passive hover/scroll keep their existing fast paths and do not mutate contact state.
    val effSource = if (!isMouse && !isHover && masked != MotionEvent.ACTION_SCROLL) {
        hoverInputState?.resolveContactSource(masked, ev.downTime, candidateSource) ?: candidateSource
    } else candidateSource
    val motionFlags = WindowStylusInputPolicy.sanitizeForwardedMotionFlags(ev.flags)
    val normButtonState = if (
        isMouse &&
        (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_MOVE) &&
        ev.buttonState == 0
    ) {
        MotionEvent.BUTTON_PRIMARY
    } else {
        ev.buttonState
    }
    if (masked == MotionEvent.ACTION_SCROLL) {
        if (hoverInputState != null && !hoverInputState.tryClaimScroll(ev.eventTime)) return true
        WindowSmoothScrollDispatcher.enqueue(
            windowId = win.windowId,
            mappedX = xs[0],
            mappedY = ys[0],
            rawH = ev.getAxisValue(MotionEvent.AXIS_HSCROLL),
            rawV = ev.getAxisValue(MotionEvent.AXIS_VSCROLL),
        )
        return true
    }
    val hScroll = 0f
    val vScroll = 0f

    // Only pen streams allocate the optional advanced-axis payload.
    val penAxes = if (hasStylus) FloatArray(count * 3).also { axes ->
        for (i in 0 until count) {
            axes[i * 3] = ev.getOrientation(i)
            axes[i * 3 + 1] = ev.getAxisValue(MotionEvent.AXIS_TILT, i)
            axes[i * 3 + 2] = ev.getAxisValue(MotionEvent.AXIS_DISTANCE, i)
        }
    } else null
    val historyCount = if (hasStylus && masked == MotionEvent.ACTION_MOVE) ev.historySize.coerceAtMost(16) else 0
    val historyStart = ev.historySize - historyCount
    val penHistoryTimes = if (historyCount > 0) LongArray(historyCount) { ev.getHistoricalEventTime(historyStart + it) } else null
    val penHistorySamples = if (historyCount > 0) FloatArray(historyCount * count * 6).also { samples ->
        for (frame in 0 until historyCount) for (i in 0 until count) {
            val pos = historyStart + frame
            val base = (frame * count + i) * 6
            samples[base] = CompositorGeometry.mapViewToDisplayCoord(ev.getHistoricalX(i, pos), viewW, cw)
            samples[base + 1] = mapViewYToDisplayY(ev.getHistoricalY(i, pos), viewH, ch, cropTopDisplayPx)
            samples[base + 2] = ev.getHistoricalPressure(i, pos)
            samples[base + 3] = ev.getHistoricalOrientation(i, pos)
            samples[base + 4] = ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, i, pos)
            samples[base + 5] = ev.getHistoricalAxisValue(MotionEvent.AXIS_DISTANCE, i, pos)
        }
    } else null
    BridgeClient.injectWindowMotionOneway(
        windowId = win.windowId,
        action = ev.action,
        downTime = ev.downTime,
        eventTime = ev.eventTime,
        source = effSource,
        buttonState = normButtonState,
        actionButton = 0,
        hScroll = hScroll,
        vScroll = vScroll,
        pointerIds = ids,
        toolTypes = toolTypes,
        xs = xs,
        ys = ys,
        pressures = pressures,
        motionFlags = motionFlags,
        touchMajors = touchMajors,
        touchMinors = touchMinors,
        penAxes = penAxes,
        penHistoryTimes = penHistoryTimes,
        penHistorySamples = penHistorySamples,
    )
    return true
}
