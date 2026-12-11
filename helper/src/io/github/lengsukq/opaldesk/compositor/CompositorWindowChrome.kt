package io.github.lengsukq.opaldesk.compositor

import android.os.SystemClock
import io.github.lengsukq.opaldesk.ui.desktopMotionClick
import android.view.MotionEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.stringResource
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.ui.OpalText
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.ResizeEdge
import io.github.lengsukq.opaldesk.protocol.WindowRect
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalPalette
import kotlin.math.hypot
import kotlin.math.roundToInt

@Composable
internal fun HeaderSubtleIconButton(
    glyph: ChromeGlyph,
    focused: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .desktopMotionClick(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        OpalGlyphIcon(
            glyph = glyph,
            tint = if (focused) OpalPalette.TextSecondary else OpalPalette.TextMuted,
            size = 13.dp,
        )
    }
}

@Composable
internal fun HeaderDpiButton(focused: Boolean, onClick: () -> Unit) {
    val description = stringResource(R.string.taskbar_ctx_custom_dpi)
    Box(
        modifier = Modifier
            .size(width = 28.dp, height = 24.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (focused) OpalPalette.ChipFill else Color.Transparent)
            .semantics { contentDescription = description }
            .desktopMotionClick(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        OpalText(text = "%", fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            color = if (focused) OpalPalette.TextSecondary else OpalPalette.TextMuted, maxLines = 1)
    }
}

@Composable
internal fun BoxScope.ResizeHandleZone(
    edge: ResizeEdge,
    alignment: Alignment,
    sizeModifier: Modifier,
    window: CompositorWindow,
    headerHeightPx: Int,
    getFrameCoords: () -> LayoutCoordinates?,
    canvasW: Int,
    canvasH: Int,
    densityVal: Float,
    onDragStarted: () -> Unit,
    onLiveFrameChanged: (WindowRect) -> Unit,
    onCommitFrame: (WindowRect) -> Unit,
    onDragCancelled: () -> Unit,
    showGrip: Boolean = false,
    topBarDp: Float = CompositorGeometry.TOP_BAR_DP,
    stageArea: WindowRect? = null,
) {
    val visualGeometry = LocalWindowVisualGeometry.current
    val latestWin by rememberUpdatedState(window)
    val latestHeaderPx by rememberUpdatedState(headerHeightPx)
    val latestGetFrameCoords by rememberUpdatedState(getFrameCoords)
    val latestTopBarDp by rememberUpdatedState(topBarDp)
    val latestStageArea by rememberUpdatedState(stageArea)
    val latestOnStart by rememberUpdatedState(onDragStarted)
    val latestOnLive by rememberUpdatedState(onLiveFrameChanged)
    val latestOnCommit by rememberUpdatedState(onCommitFrame)
    val latestOnCancel by rememberUpdatedState(onDragCancelled)
    val probeRefreshRate by rememberUpdatedState(androidx.compose.ui.platform.LocalView.current.display?.refreshRate ?: 60f)
    var handleCoords by remember(window.windowId, edge) { mutableStateOf<LayoutCoordinates?>(null) }

    Box(
        modifier = Modifier
            .align(alignment)
            .zIndex(20f)
            .then(sizeModifier)
            .onGloballyPositioned { handleCoords = it }
            .pointerInput(window.windowId, edge, canvasW, canvasH) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // Consume immediately so TextureView underneath never steals corner/edge resize drags;
                    // if the gesture ends without crossing drag slop, forward it as a genuine tap/click
                    // into the underlying VirtualDisplay so bottom-left / bottom-right buttons remain clickable.
                    down.consume()
                    val startRoot = handleCoords?.localToRoot(down.position) ?: down.position
                    val dragSlopPx = if (down.type == PointerType.Mouse) {
                        maxOf(4.0, (3f * densityVal).toDouble())
                    } else {
                        viewConfiguration.touchSlop.toDouble().coerceAtLeast(8.0)
                    }
                    val base = visualGeometry?.dragFrameOrLogical(latestWin) ?: latestWin.frame
                    var cur = base
                    var moved = false
                    var committed = false
                    var frameProbe: WindowFrameProbe? = null

                    if (!latestWin.focused) {
                        BridgeClient.sendWindowActionAsync(latestWin.windowId, BridgeProtocol.WinAction.FOCUS)
                    }

                    try {
                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Main)
                            val change = ev.changes.firstOrNull { it.id == down.id }
                                ?: ev.changes.firstOrNull()
                                ?: break
                            if (change.pressed) {
                                change.consume()
                                val curRoot = handleCoords?.localToRoot(change.position) ?: change.position
                                val dx = (curRoot.x - startRoot.x).roundToInt()
                                val dy = (curRoot.y - startRoot.y).roundToInt()
                                if (!moved && hypot(dx.toDouble(), dy.toDouble()) >= dragSlopPx) {
                                    moved = true
                                    frameProbe = WindowFrameProbe("resize", latestWin.windowId, probeRefreshRate)
                                    latestOnStart()
                                }
                                if (moved) {
                                    val workArea = latestStageArea
                                    cur = if (workArea != null) StageWorkspaceLayout.resize(base, workArea, edge, dx, dy, densityVal)
                                    else CompositorGeometry.computeResize(
                                        base,
                                        edge,
                                        dx,
                                        dy,
                                        canvasW,
                                        canvasH,
                                        densityVal,
                                        latestTopBarDp,
                                    )
                                    // Smooth 120fps client GPU frame scaling during drag;
                                    // avoid mid-drag VirtualDisplay.resize storms that desync SurfaceFlinger/WM.
                                    latestOnLive(cur)
                                }
                            } else {
                                change.consume()
                                if (moved && cur != base) {
                                    committed = true
                                    latestOnCommit(cur)
                                    BridgeClient.updateWindowFrameAsync(
                                        windowId = latestWin.windowId,
                                        left = cur.left,
                                        top = cur.top,
                                        right = cur.right,
                                        bottom = cur.bottom,
                                        presentation = if (latestStageArea != null) BridgeProtocol.Presentation.STAGE_AREA else BridgeProtocol.Presentation.FLOATING,
                                    )
                                } else if (!moved) {
                                    // Plain tap/click inside a corner or edge resize zone: pass through to window content.
                                    forwardResizeZoneTapToWindow(
                                        win = latestWin,
                                        visualGeometry = visualGeometry,
                                        headerHeightPx = latestHeaderPx,
                                        frameCoords = latestGetFrameCoords(),
                                        handleCoords = handleCoords,
                                        localPos = change.position,
                                        pointerType = down.type,
                                        downTimeMs = down.uptimeMillis,
                                        upTimeMs = change.uptimeMillis,
                                    )
                                }
                                break
                            }
                        }
                    } finally {
                        frameProbe?.finish(committed)
                        if (moved && !committed) {
                            latestOnCancel()
                        }
                    }
                }
            },
        contentAlignment = Alignment.BottomEnd,
    ) {
        if (showGrip) {
            val gripColor = if (window.focused) {
                OpalPalette.TextSecondary.copy(alpha = 0.72f)
            } else {
                OpalPalette.TextMuted.copy(alpha = 0.42f)
            }
            Canvas(
                modifier = Modifier
                    .padding(6.dp)
                    .size(11.dp),
            ) {
                val stroke = 1.4.dp.toPx()
                drawLine(gripColor, Offset(size.width * 0.22f, size.height), Offset(size.width, size.height * 0.22f), stroke, StrokeCap.Round)
                drawLine(gripColor, Offset(size.width * 0.62f, size.height), Offset(size.width, size.height * 0.62f), stroke, StrokeCap.Round)
            }
        }
    }
}

private fun forwardResizeZoneTapToWindow(
    win: CompositorWindow,
    visualGeometry: WindowVisualGeometryRegistry?,
    headerHeightPx: Int,
    frameCoords: LayoutCoordinates?,
    handleCoords: LayoutCoordinates?,
    localPos: Offset,
    pointerType: PointerType,
    downTimeMs: Long,
    upTimeMs: Long,
) {
    if (win.isHibernated) {
        BridgeClient.sendWindowActionAsync(win.windowId, BridgeProtocol.WinAction.WAKE)
        return
    }
    if (!win.isLive || win.displayId <= 0) return
    if (frameCoords == null || !frameCoords.isAttached || handleCoords == null || !handleCoords.isAttached) return

    val inFrame = frameCoords.localPositionOf(handleCoords, localPos)
    val surfX = inFrame.x
    val surfY = inFrame.y - headerHeightPx
    val surfW = frameCoords.size.width.coerceAtLeast(1)
    val surfH = (frameCoords.size.height - headerHeightPx).coerceAtLeast(1)
    if (surfX < 0f || surfX > surfW.toFloat() || surfY < 0f || surfY > surfH.toFloat()) return

    if (visualGeometry.isWindowPointOccluded(
            target = win,
            localX = surfX,
            localY = headerHeightPx + surfY,
            visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
        )
    ) {
        return
    }

    val mappedX = CompositorGeometry.mapViewToDisplayCoord(surfX, surfW, win.contentWidth.coerceAtLeast(2))
    val mappedY = CompositorGeometry.mapViewToDisplayCoord(surfY, surfH, win.contentHeight.coerceAtLeast(2))

    val isMouse = pointerType == PointerType.Mouse
    val toolType = when (pointerType) {
        PointerType.Mouse -> MotionEvent.TOOL_TYPE_MOUSE
        PointerType.Eraser -> MotionEvent.TOOL_TYPE_ERASER
        PointerType.Stylus -> MotionEvent.TOOL_TYPE_STYLUS
        else -> MotionEvent.TOOL_TYPE_FINGER
    }
    val source = WindowStylusInputPolicy.resolveMotionSource(isMouse = isMouse, toolTypes = intArrayOf(toolType))
    val downTime = downTimeMs.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
    val upTime = (upTimeMs.takeIf { it > 0L } ?: SystemClock.uptimeMillis()).coerceAtLeast(downTime + 1L)

    BridgeClient.injectWindowMotionOneway(
        windowId = win.windowId,
        action = MotionEvent.ACTION_DOWN,
        downTime = downTime,
        eventTime = downTime,
        source = source,
        buttonState = if (isMouse) MotionEvent.BUTTON_PRIMARY else 0,
        actionButton = 0,
        hScroll = 0f,
        vScroll = 0f,
        pointerIds = intArrayOf(0),
        toolTypes = intArrayOf(toolType),
        xs = floatArrayOf(mappedX),
        ys = floatArrayOf(mappedY),
        pressures = floatArrayOf(1f),
    )
    BridgeClient.injectWindowMotionOneway(
        windowId = win.windowId,
        action = MotionEvent.ACTION_UP,
        downTime = downTime,
        eventTime = upTime,
        source = source,
        buttonState = 0,
        actionButton = 0,
        hScroll = 0f,
        vScroll = 0f,
        pointerIds = intArrayOf(0),
        toolTypes = intArrayOf(toolType),
        xs = floatArrayOf(mappedX),
        ys = floatArrayOf(mappedY),
        pressures = floatArrayOf(0f),
    )
}
