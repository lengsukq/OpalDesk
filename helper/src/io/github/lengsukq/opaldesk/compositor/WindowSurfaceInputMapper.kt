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
import io.github.lengsukq.opaldesk.prefs.AppPrefs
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
internal fun Modifier.windowSurfaceHoverAndScrollInput(
    windowId: Int,
    getCurrentWindow: () -> CompositorWindow,
    getCurrentHeaderPx: () -> Int,
    getCurrentCropTopPx: () -> Int,
    hoverInputState: WindowHoverInputState,
): Modifier = pointerInput(windowId, "mouse_hover_and_scroll") {
    awaitPointerEventScope {
        while (true) {
            val ev = awaitPointerEvent(PointerEventPass.Initial)
            val change = if (ev.type == PointerEventType.Scroll) {
                ev.changes.firstOrNull { it.scrollDelta.x != 0f || it.scrollDelta.y != 0f }
            } else {
                ev.changes.firstOrNull {
                    (it.type == PointerType.Mouse || it.type == PointerType.Stylus || it.type == PointerType.Eraser) &&
                        !it.pressed && !it.previousPressed
                }
            } ?: continue
            if (ev.type == PointerEventType.Scroll) {
                val delta = change.scrollDelta
                val vScroll = -delta.y
                val hScroll = delta.x
                if (vScroll != 0f || hScroll != 0f) {
                    val win = getCurrentWindow()
                    val canvasX = win.frame.left + change.position.x
                    val canvasY = win.frame.top + (if (win.isFullscreen) 0 else getCurrentHeaderPx()) + change.position.y
                    val occluded = CompositorGeometry.isPointOccludedByHigherWindow(
                        target = win,
                        canvasX = canvasX,
                        canvasY = canvasY,
                        visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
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
                        val canvasX = win.frame.left + change.position.x
                        val canvasY = win.frame.top + (if (win.isFullscreen) 0 else getCurrentHeaderPx()) + change.position.y
                        val occluded = ev.type != PointerEventType.Exit && CompositorGeometry.isPointOccludedByHigherWindow(
                            target = win,
                            canvasX = canvasX,
                            canvasY = canvasY,
                            visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                        )
                        val hoverAction = when (ev.type) {
                            PointerEventType.Enter -> MotionEvent.ACTION_HOVER_ENTER
                            PointerEventType.Exit -> MotionEvent.ACTION_HOVER_EXIT
                            else -> MotionEvent.ACTION_HOVER_MOVE
                        }
                        val evtTime = change.uptimeMillis.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
                        if (!occluded && hoverInputState.tryClaimHover(isStylusOrEraser, hoverAction, evtTime)) {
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

internal fun isMouseMotionEvent(ev: MotionEvent): Boolean =
    (ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
        (ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)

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
    if (cropTopDisplayPx <= 0 || cropTopDisplayPx >= contentH - 2) {
        return CompositorGeometry.mapViewToDisplayCoord(viewY, viewH, contentH)
    }
    val visibleH = (contentH - cropTopDisplayPx).coerceAtLeast(2)
    val norm = (viewY / viewH.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    return (cropTopDisplayPx + norm * (visibleH - 1)).coerceIn(0f, (contentH - 1).toFloat())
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
): Boolean {
    if (ev == null || viewW <= 0 || viewH <= 0) return false
    val masked = ev.actionMasked
    if (masked == MotionEvent.ACTION_BUTTON_PRESS || masked == MotionEvent.ACTION_BUTTON_RELEASE) {
        val canvasX = win.frame.left + ev.x
        val canvasY = win.frame.top + (if (win.isFullscreen) 0 else headerHeightPx) + ev.y
        if (CompositorGeometry.isPointOccludedByHigherWindow(
                target = win,
                canvasX = canvasX,
                canvasY = canvasY,
                visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
            )
        ) {
            return false
        }
        if (masked == MotionEvent.ACTION_BUTTON_PRESS) {
            if (!win.focused) onFocusRequested()
            val btnCode = extractMouseButtonCode(ev.actionButton, ev.buttonState)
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
        // Consume mouse button generic events locally without injecting invalid ACTION_BUTTON_PRESS/RELEASE
        // into IInputManager (actual click press/release is delivered cleanly via onTouchListener ACTION_DOWN/UP).
        return isMouseMotionEvent(ev)
    }
    if (masked == MotionEvent.ACTION_HOVER_ENTER ||
        masked == MotionEvent.ACTION_HOVER_MOVE ||
        masked == MotionEvent.ACTION_HOVER_EXIT
    ) {
        val tool0 = if (ev.pointerCount > 0) ev.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        val isStylusOrEraser = WindowStylusInputPolicy.isStylusToolType(tool0)
        if (!hoverInputState.tryClaimHover(isStylusOrEraser, masked, ev.eventTime)) {
            return true
        }
        return forwardMotionEventToWindow(
            viewW, viewH, ev, win, headerHeightPx, cropTopDisplayPx, onFocusRequested, hoverInputState,
        )
    }
    if (masked == MotionEvent.ACTION_SCROLL) {
        return forwardMotionEventToWindow(
            viewW, viewH, ev, win, headerHeightPx, cropTopDisplayPx, onFocusRequested, hoverInputState,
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
): Boolean {
    if (ev == null || viewW <= 0 || viewH <= 0) return false
    val masked = ev.actionMasked
    val canvasX = win.frame.left + ev.x
    val canvasY = win.frame.top + (if (win.isFullscreen) 0 else headerHeightPx) + ev.y
    // Geometric Z-order occlusion guard: never accept clicks/hovers underneath a higher-Z floating window
    if (masked == MotionEvent.ACTION_DOWN ||
        masked == MotionEvent.ACTION_HOVER_ENTER ||
        masked == MotionEvent.ACTION_HOVER_MOVE ||
        masked == MotionEvent.ACTION_SCROLL
    ) {
        if (CompositorGeometry.isPointOccludedByHigherWindow(
                target = win,
                canvasX = canvasX,
                canvasY = canvasY,
                visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
            )
        ) {
            return false
        }
    }
    if (isMouseMotionEvent(ev)) {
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
    val compatibilityEnabled = AppPrefs.stylusCompatibilityFlow.value
    val candidateSource = if (compatibilityEnabled && !isMouse && !isHover &&
        (ev.source == InputDevice.SOURCE_TOUCHSCREEN || ev.source == InputDevice.SOURCE_STYLUS)) {
        ev.source
    } else WindowStylusInputPolicy.resolveMotionSource(isMouse, toolTypes)
    val effSource = if (compatibilityEnabled) {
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
    )
    return true
}
