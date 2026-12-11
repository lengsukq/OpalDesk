package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.ui.OpalShapes

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.ResizeEdge
import io.github.lengsukq.opaldesk.protocol.WindowRect
import io.github.lengsukq.opaldesk.ui.DesktopMotion
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.desktopTitleBarFilm
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.WindowTrafficLightCluster
import io.github.lengsukq.opaldesk.ui.WindowTrafficLightPolicy
import io.github.lengsukq.opaldesk.ui.MacTrafficLightButton
import io.github.lengsukq.opaldesk.ui.TrafficLightType
import io.github.lengsukq.opaldesk.bar.*
import androidx.compose.foundation.layout.widthIn
import kotlinx.coroutines.delay
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Unified Single-RenderNode macOS-styled Window Container:
 * Traffic-light header chrome, squircle-like rounded clip, layered elevation shadow,
 * 8-way live resize handles, and hardware `TextureView` move & resize in strict GPU lockstep.
 */
@Composable
fun CompositorWindowFrameNode(
    window: CompositorWindow,
    canvasW: Int,
    canvasH: Int,
    dockInsetDp: Float = CompositorGeometry.DOCK_INSET_DP,
    topBarDp: Float = CompositorGeometry.TOP_BAR_DP,
    occludedByFullscreen: Boolean = false,
    onSnapPreviewChanged: (WindowRect?) -> Unit,
    modifier: Modifier = Modifier,
    onWindowInteraction: () -> Unit = {},
    onOpenAppDpi: (() -> Unit)? = null,
    onOpenHeaderMenu: (WindowHeaderMenuRequest) -> Unit = {},
    onStageDrop: (Offset) -> Boolean = { false },
    onStageHover: (Offset?) -> Boolean = { false },
    stageCenterSnap: Boolean = false,
    stageWorkArea: WindowRect? = null,
    onStageMinimize: (() -> Unit)? = null,
    onStageSnap: (String, WindowRect) -> Unit = { _, _ -> },
    topCropPreviewDp: Int? = null,
    animateEntrance: Boolean = false,
    restoringWindow: Boolean = false,
    suppressWindowMotion: Boolean = false,
    leftDockInsetDp: Float = 0f,
    rightDockInsetDp: Float = 0f,
) {
    val ctx = LocalContext.current
    val visualGeometry = LocalWindowVisualGeometry.current
    androidx.compose.runtime.DisposableEffect(visualGeometry, window.windowId) {
        onDispose { visualGeometry?.remove(window.windowId) }
    }
    val density = LocalDensity.current
    val densityVal = density.density
    val currentWin by rememberUpdatedState(window)
    val closeToken = WindowCloseMotion.token(window.windowId)
    val currentCloseToken by rememberUpdatedState(closeToken)
    val currentWindowInteraction by rememberUpdatedState(onWindowInteraction)
    val currentStageDrop by rememberUpdatedState(onStageDrop)
    val currentStageHover by rememberUpdatedState(onStageHover)
    val currentStageCenterSnap by rememberUpdatedState(stageCenterSnap)
    val currentStageArea by rememberUpdatedState(stageWorkArea)
    val currentOnStageSnap by rememberUpdatedState(onStageSnap)
    val currentDockInsetDp by rememberUpdatedState(dockInsetDp)
    val currentTopBarDp by rememberUpdatedState(topBarDp)
    val currentLeftDockDp by rememberUpdatedState(leftDockInsetDp)
    val currentRightDockDp by rememberUpdatedState(rightDockInsetDp)

    var isInteracting by remember(window.windowId) { mutableStateOf(false) }
    var liveFrame by remember(window.windowId) { mutableStateOf(window.frame) }
    var pendingCommitFrame by remember(window.windowId) { mutableStateOf<WindowRect?>(null) }
    var resizeCommitToken by remember(window.windowId) { mutableLongStateOf(0L) }
    var resizeCommitShrink by remember(window.windowId) { mutableStateOf(false) }

    fun armResizeBridge(shrinking: Boolean) {
        LiveWindowPreviewRegistry.armResizeBridgeSync(currentWin.windowId)
        resizeCommitShrink = shrinking
        resizeCommitToken += 1L
    }

    fun snapFrame(presentation: String): WindowRect =
        currentStageArea?.let { StageWorkspaceLayout.snap(it, presentation, (8 * densityVal).roundToInt()) }
            ?: CompositorGeometry.computeSnapPreviewRect(presentation, canvasW, canvasH, densityVal, currentDockInsetDp, currentTopBarDp,
                currentLeftDockDp, currentRightDockDp)

    fun commitStageFrame(frame: WindowRect) {
        armResizeBridge(shrinking = frame.width < currentWin.frame.width || frame.height < currentWin.frame.height)
        liveFrame = frame
        pendingCommitFrame = frame
        BridgeClient.updateWindowFrameAsync(currentWin.windowId, frame.left, frame.top, frame.right, frame.bottom, BridgeProtocol.Presentation.STAGE_AREA)
    }

    var stageRestoreFrame by remember(window.windowId) { mutableStateOf<WindowRect?>(null) }
    fun toggleStageFill(): Boolean {
        val area = currentStageArea ?: return false
        if (currentWin.isFullscreen) return false
        val current = currentWin.frame
        val frame = if (current == area) {
            stageRestoreFrame?.let { StageWorkspaceLayout.clamp(it, area) }?.takeIf { it != area }
                ?: StageWorkspaceLayout.fit(WindowRect(0, 0, (area.width * .78f).toInt(), (area.height * .78f).toInt()), area, true).let { StageWorkspaceLayout.clamp(it, area) }
        } else {
            stageRestoreFrame = current
            area
        }
        commitStageFrame(frame)
        return true
    }

    // Keep displaying locally committed frame until daemon confirms it (eliminates drop flicker)
    LaunchedEffect(window.frame, isInteracting, pendingCommitFrame) {
        if (isInteracting) return@LaunchedEffect
        val pending = pendingCommitFrame
        if (pending == null || window.frame == pending) {
            pendingCommitFrame = null
            liveFrame = window.frame
        } else {
            delay(360L)
            pendingCommitFrame = null
            liveFrame = currentWin.frame
        }
    }

    val activeFrame = if (isInteracting || pendingCommitFrame != null) liveFrame else window.frame
    val isFullscreen = window.isFullscreen
    val winShape = RoundedCornerShape(
        when {
            isFullscreen -> 0.dp
            window.isMaximized -> OpalShapes.compactRadius
            else -> OpalShapes.windowRadius
        },
    )
    val borderColor by animateColorAsState(if (window.focused) OpalPalette.BorderFocused else OpalPalette.BorderHairline,
        tween(DesktopMotion.FOCUS, easing = DesktopMotion.Ease), label = "windowBorder")
    val headerBg by animateColorAsState(if (window.focused) OpalPalette.GlassHeaderFocused else OpalPalette.GlassHeaderUnfocused,
        tween(DesktopMotion.FOCUS, easing = DesktopMotion.Ease), label = "windowHeader")
    val appIcon = remember(window.appKey) {
        AppCatalogRepository.getAppIcon(ctx, window.pkg, window.userId, window.profileType)
    }

    val frameWidthDp = with(density) { activeFrame.width.coerceAtLeast(220).toDp() }
    val frameHeightDp = with(density) { activeFrame.height.coerceAtLeast(220).toDp() }
    val headerHeightPx = if (isFullscreen) 0 else with(density) { CompositorGeometry.HEADER_HEIGHT_DP.dp.roundToPx() }
    val currentHeaderHeightPx by rememberUpdatedState(headerHeightPx)
    val swapHeaderButtons by AppPrefs.swapWindowHeaderButtonsFlow.collectAsState()
    val barLayouts by BarLayoutStore.observe(ctx).collectAsState()
    val customHeader = barLayouts[BarKind.WINDOW] ?: BarComponentRegistry.default(BarKind.WINDOW, swapHeaderButtons)

    var frameCoords by remember(window.windowId) { mutableStateOf<LayoutCoordinates?>(null) }

    Box(
        modifier = modifier
            .offset { IntOffset(activeFrame.left, activeFrame.top) }
            .size(width = frameWidthDp, height = frameHeightDp)
            .windowGeometryMotion(activeFrame, isFullscreen, isInteracting || suppressWindowMotion,
                animateEntrance && !suppressWindowMotion, window.appKey, restoringWindow, window.windowId, closeToken,
                softenFloatingClose = !isFullscreen && !window.isMaximized &&
                    window.presentation == BridgeProtocol.Presentation.FLOATING && currentStageArea == null)
            .onGloballyPositioned { frameCoords = it; visualGeometry?.update(window.windowId, it) }
            // Focus title chrome immediately. Live content is focused by the daemon before DOWN
            // injection; hibernated content owns its WAKE click. Do not reorder their gesture
            // by independently raising the window from this ancestor on the Initial pass.
            // Absorb
            // any leftover unconsumed pointer event on the bottom-up Main pass (NEVER Final, which is
            // top-down and would cancel AndroidView TextureView ACTION_MOVE drags/scrolls!).
            .pointerInput(window.windowId, "focus_and_shield") {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (currentCloseToken != null || currentWin.stageParked) {
                        down.consume()
                        do {
                            val ev = awaitPointerEvent(PointerEventPass.Initial)
                            ev.changes.forEach { it.consume() }
                        } while (ev.changes.any { it.pressed })
                        return@awaitEachGesture
                    }
                    currentWindowInteraction()
                    fun requestFocusIfVisible() {
                        if (currentWin.focused) return
                        val pt = down.position
                        val occluded = visualGeometry.isWindowPointOccluded(
                            target = currentWin,
                            localX = pt.x,
                            localY = pt.y,
                            visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                        )
                        if (!occluded) {
                            BridgeClient.sendWindowActionAsync(currentWin.windowId, BridgeProtocol.WinAction.FOCUS)
                        }
                    }
                    val titlePress = !currentWin.isFullscreen && down.position.y < currentHeaderHeightPx
                    if (titlePress) requestFocusIfVisible()
                    // Shield only a DOWN which no child claimed. Consuming unclaimed MOVE/UP
                    // after a child accepted DOWN cancels Foundation touch clicks and drags.
                    val first = awaitPointerEvent(PointerEventPass.Main)
                    val shieldOwnsGesture = first.changes.none { it.isConsumed }
                    if (!titlePress && shieldOwnsGesture) requestFocusIfVisible()
                    if (shieldOwnsGesture) first.changes.forEach { it.consume() }
                    if (first.changes.any { it.pressed }) {
                        do {
                            val ev = awaitPointerEvent(PointerEventPass.Main)
                            if (shieldOwnsGesture) ev.changes.forEach { if (!it.isConsumed) it.consume() }
                        } while (ev.changes.any { it.pressed })
                    }
                }
            },
    ) {
        // Keep a SINGLE stable Column + WindowSurfaceHost composition slot across FLOATING / MAXIMIZED / FULLSCREEN
        // so entering or exiting fullscreen in streaming apps (Moonlight, UU远程) NEVER unmounts/recreates TextureView,
        // while skipping offscreen shadow/clip/border RenderNode layers in fullscreen to save GPU VRAM.
        val columnModifier = when {
            isFullscreen -> Modifier
                .fillMaxSize()
                .background(OpalPalette.WindowCanvasBg)
            window.isMaximized -> Modifier
                .fillMaxSize()
                .clip(winShape)
                .background(OpalPalette.WindowCanvasBg)
                .border(0.9.dp, borderColor, winShape)
            else -> Modifier
                .fillMaxSize()
                .shadow(
                    elevation = if (window.focused) 24.dp else 8.dp,
                    shape = winShape,
                    clip = false,
                )
                .clip(winShape)
                .background(OpalPalette.WindowCanvasBg)
                .border(0.9.dp, borderColor, winShape)
        }
        Column(
            modifier = columnModifier,
        ) {
            if (!isFullscreen) {
            // macOS 36dp Title Bar Chrome — unified root-space drag + tap/double-tap gesture
            var titleCoords by remember(window.windowId) { mutableStateOf<LayoutCoordinates?>(null) }
            val probeRefreshRate by rememberUpdatedState(androidx.compose.ui.platform.LocalView.current.display?.refreshRate ?: 60f)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(CompositorGeometry.HEADER_HEIGHT_DP.dp)
                    .desktopTitleBarFilm(headerBg)
                    .onGloballyPositioned { titleCoords = it }
                    .pointerInput(window.windowId, canvasW, canvasH) {
                        var lastTapMs = 0L
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = true)
                            // The title bar owns this gesture only after child chrome
                            // declined DOWN on the Main pass.
                            down.consume()
                            val startRoot = titleCoords?.localToRoot(down.position) ?: down.position
                            val slop = viewConfiguration.touchSlop
                            var dragging = false
                            var startFrame = currentWin.frame
                            var lastLive = startFrame
                            var activeSnap: String? = null
                            var committed = false
                            var frameProbe: WindowFrameProbe? = null

                            try {
                                while (true) {
                                    val ev = awaitPointerEvent(PointerEventPass.Main)
                                    val change = ev.changes.firstOrNull { it.id == down.id }
                                        ?: break
                                    // Child controls own consumed gestures; do not turn their touch into a title-bar drag.
                                    if (change.isConsumed) break
                                    val curRoot = titleCoords?.localToRoot(change.position) ?: change.position
                                    val dx = curRoot.x - startRoot.x
                                    val dy = curRoot.y - startRoot.y

                                    if (!dragging && change.pressed && hypot(dx, dy) >= slop) {
                                        dragging = true
                                        frameProbe = WindowFrameProbe("move", currentWin.windowId, probeRefreshRate)
                                        isInteracting = true
                                        pendingCommitFrame = null
                                        activeSnap = null
                                        val stage = currentStageArea
                                        startFrame = if (stage != null && currentWin.frame == stage) {
                                            val original = stageRestoreFrame?.takeIf { it != stage }
                                            val w = original?.width ?: (stage.width * .76f).roundToInt()
                                            val h = original?.height ?: (stage.height * .76f).roundToInt()
                                            val fraction = ((startRoot.x - stage.left) / stage.width).coerceIn(.08f, .92f)
                                            val l = (startRoot.x - w * fraction).roundToInt()
                                            val t = currentWin.frame.top
                                            WindowRect(l, t, l + w, t + h).let { StageWorkspaceLayout.clamp(it, stage) }
                                        } else if (currentWin.presentation != BridgeProtocol.Presentation.FLOATING) {
                                            val portraitCanvas = canvasH > canvasW
                                            val w = (canvasW * (if (portraitCanvas) 0.90f else 0.56f))
                                                .roundToInt().coerceAtLeast(320)
                                            val h = (canvasH * (if (portraitCanvas) 0.54f else 0.68f))
                                                .roundToInt().coerceAtLeast(300)
                                            val l = (startRoot.x.roundToInt() - w / 2)
                                                .coerceIn(10, (canvasW - w - 10).coerceAtLeast(10))
                                            val t = (currentWin.frame.top + 6).coerceAtLeast(
                                                CompositorGeometry.dpToPx(currentTopBarDp, densityVal),
                                            )
                                            WindowRect(l, t, l + w, t + h)
                                        } else {
                                            visualGeometry?.dragFrameOrLogical(currentWin) ?: currentWin.frame
                                        }
                                        lastLive = startFrame
                                        liveFrame = startFrame
                                        if (!currentWin.focused) {
                                            BridgeClient.sendWindowActionAsync(
                                                currentWin.windowId,
                                                BridgeProtocol.WinAction.FOCUS,
                                            )
                                        }
                                    }

                                    if (dragging) {
                                        if (change.pressed) {
                                            change.consume()
                                            val next = CompositorGeometry.clampMove(
                                                startFrame,
                                                dx.roundToInt(),
                                                dy.roundToInt(),
                                                canvasW,
                                                canvasH,
                                                densityVal,
                                                currentTopBarDp,
                                            )
                                            val fitted = currentStageArea?.let { StageWorkspaceLayout.clamp(next, it) } ?: next
                                            lastLive = fitted
                                            liveFrame = fitted

                                            val overStage = currentStageHover(curRoot)
                                            val edgeSnap = CompositorGeometry.detectSnapPresentation(
                                                curRoot.x.roundToInt().coerceIn(0, canvasW),
                                                curRoot.y.roundToInt().coerceIn(0, canvasH),
                                                canvasW,
                                                canvasH,
                                                densityVal,
                                                currentTopBarDp,
                                                currentLeftDockDp,
                                                currentRightDockDp,
                                            )
                                            val area = currentStageArea
                                            val stageSnap = area?.let { StageWorkspaceLayout.detectSnap(it, curRoot.x, curRoot.y, densityVal, canvasW, canvasH) }
                                            val snap = if (overStage) null else if (area != null) stageSnap else (edgeSnap
                                                ?: if (currentStageCenterSnap && StageSnapPolicy.isCenterTarget(curRoot.x, curRoot.y, canvasW, canvasH)) BridgeProtocol.Presentation.MAXIMIZED else null)
                                            activeSnap = snap
                                            onSnapPreviewChanged(
                                                snap?.let {
                                                    snapFrame(it)
                                                },
                                            )
                                        } else {
                                            change.consume()
                                            if (currentStageDrop(curRoot)) {
                                                // The group transaction owns visibility; do not commit a snap/frame
                                                // when a window was dropped on the Stage rail.
                                                break
                                            }
                                            val snap = currentStageArea?.let { StageWorkspaceLayout.detectSnap(it, curRoot.x, curRoot.y, densityVal, canvasW, canvasH) }
                                                ?: activeSnap.takeIf { currentStageArea == null }
                                            if (snap == BridgeProtocol.Presentation.MAXIMIZED && currentStageArea != null && currentWin.frame != currentStageArea) {
                                                stageRestoreFrame = currentWin.frame
                                            }
                                            val finalFrame = if (snap != null) {
                                                snapFrame(snap)
                                            } else {
                                                lastLive
                                            }
                                            if (finalFrame.width != currentWin.frame.width || finalFrame.height != currentWin.frame.height) {
                                                armResizeBridge(
                                                    shrinking = finalFrame.width < currentWin.frame.width ||
                                                        finalFrame.height < currentWin.frame.height,
                                                )
                                            }
                                            liveFrame = finalFrame
                                            pendingCommitFrame = finalFrame
                                            committed = true
                                            if (currentStageArea != null && snap != null) {
                                                currentOnStageSnap(snap, finalFrame)
                                            } else {
                                                BridgeClient.updateWindowFrameAsync(
                                                    windowId = currentWin.windowId,
                                                    left = finalFrame.left,
                                                    top = finalFrame.top,
                                                    right = finalFrame.right,
                                                    bottom = finalFrame.bottom,
                                                    presentation = if (currentStageArea != null) BridgeProtocol.Presentation.STAGE_AREA else snap ?: BridgeProtocol.Presentation.FLOATING,
                                                )
                                            }
                                            break
                                        }
                                    } else if (!change.pressed) {
                                        if (!change.isConsumed) {
                                            val now = SystemClock.uptimeMillis()
                                            if (now - lastTapMs <= 280L) {
                                                lastTapMs = 0L
                                                if (!toggleStageFill()) {
                                                    armResizeBridge(shrinking = currentWin.isMaximized || currentWin.isFullscreen)
                                                    BridgeClient.sendWindowActionAsync(currentWin.windowId, BridgeProtocol.WinAction.TOGGLE_MAXIMIZE)
                                                }
                                            } else {
                                                lastTapMs = now
                                                if (!currentWin.focused) {
                                                    BridgeClient.sendWindowActionAsync(
                                                        currentWin.windowId,
                                                        BridgeProtocol.WinAction.FOCUS,
                                                    )
                                                }
                                            }
                                        }
                                        break
                                    }
                                }
                            } finally {
                                frameProbe?.finish(committed)
                                currentStageHover(null)
                                onSnapPreviewChanged(null)
                                if (dragging && !committed) {
                                    pendingCommitFrame = null
                                    liveFrame = currentWin.frame
                                }
                                isInteracting = false
                            }
                        }
                    }
                    .padding(horizontal = WindowHeaderPolicy.HORIZONTAL_PADDING_DP.dp),
            ) {
                val pinnedIds by io.github.lengsukq.opaldesk.protocol.OpalWindowPinStore.pinnedIdsFlow.collectAsState()
                val isPinned = pinnedIds.contains(window.windowId)
                val closeAction: () -> Unit = {
                    BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.CLOSE)
                }
                val minimizeAction: () -> Unit = {
                    if (onStageMinimize != null) onStageMinimize()
                    else BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.MINIMIZE)
                }
                val fullscreenAction: () -> Unit = {
                    if (!toggleStageFill()) {
                        armResizeBridge(shrinking = WindowTrafficLightPolicy.shouldArmShrinkOnFullscreenToggle(window.isFullscreen))
                        BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.TOGGLE_FULLSCREEN)
                    }
                }
                val backAction: () -> Unit = {
                    BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.SEND_BACK)
                }
                val headerPlan = remember(customHeader, frameWidthDp, onOpenAppDpi != null, appIcon != null) {
                    WindowHeaderPolicy.resolve(customHeader, frameWidthDp.value, onOpenAppDpi != null, appIcon != null)
                }
                val renderMore: @Composable () -> Unit = {
                    HeaderMoreButton(focused = window.focused) { anchor ->
                            val actions = buildList {
                                val callbacks = buildMap<WindowHeaderCommand, () -> Unit> {
                                    put(WindowHeaderCommand.CLOSE, closeAction)
                                    put(WindowHeaderCommand.MINIMIZE, minimizeAction)
                                    put(WindowHeaderCommand.FULLSCREEN, fullscreenAction)
                                    put(WindowHeaderCommand.BACK, backAction)
                                    if (onOpenAppDpi != null) put(WindowHeaderCommand.DPI, onOpenAppDpi)
                                }
                                headerPlan.overflowCommands(callbacks.keys).forEach { command ->
                                    add(WindowHeaderAction(ctx.getString(command.labelRes), icon = command.icon, run = callbacks.getValue(command)))
                                }
                                add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.window_header_pin), selected = isPinned, icon = WindowMenuIcon.PIN) {
                                    io.github.lengsukq.opaldesk.protocol.OpalWindowPinStore.toggle(currentWin.windowId)
                                })
                                fun snap(presentation: String) {
                                    val rect = snapFrame(presentation)
                                    armResizeBridge(shrinking = rect.width < currentWin.frame.width || rect.height < currentWin.frame.height)
                                    if (currentStageArea != null) currentOnStageSnap(presentation, rect)
                                    else BridgeClient.updateWindowFrameAsync(currentWin.windowId, rect.left, rect.top, rect.right, rect.bottom, presentation)
                                }
                                add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.taskbar_ctx_snap_left), icon = WindowMenuIcon.SNAP_LEFT) {
                                    snap(BridgeProtocol.Presentation.SNAP_LEFT)
                                })
                                add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.taskbar_ctx_snap_right), icon = WindowMenuIcon.SNAP_RIGHT) {
                                    snap(BridgeProtocol.Presentation.SNAP_RIGHT)
                                })
                                val filled = window.isMaximized || stageWorkArea == window.frame
                                add(WindowHeaderAction(ctx.getString(if (filled)
                                    io.github.lengsukq.opaldesk.R.string.taskbar_ctx_restore_size else io.github.lengsukq.opaldesk.R.string.taskbar_ctx_maximize), icon = if (filled) WindowMenuIcon.RESTORE else WindowMenuIcon.MAXIMIZE) {
                                    if (!toggleStageFill()) {
                                        armResizeBridge(shrinking = currentWin.isMaximized)
                                        BridgeClient.sendWindowActionAsync(currentWin.windowId, BridgeProtocol.WinAction.TOGGLE_MAXIMIZE)
                                    }
                                })
                                if (stageWorkArea != null) add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.stage_true_fullscreen), icon = WindowMenuIcon.MAXIMIZE) {
                                    armResizeBridge(shrinking = false)
                                    BridgeClient.sendWindowActionAsync(currentWin.windowId, BridgeProtocol.WinAction.TOGGLE_FULLSCREEN)
                                })
                                add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.window_header_reload), dividerBefore = true, icon = WindowMenuIcon.RELOAD) {
                                    BridgeClient.sendWindowActionAsync(currentWin.windowId, BridgeProtocol.WinAction.RELOAD_APP)
                                })

                            }
                            onOpenHeaderMenu(WindowHeaderMenuRequest(window.windowId, anchor, actions))
                        }
                }
                Box(Modifier.weight(1f)) {
                    BarLayoutRenderer(headerPlan.layout, scrollable = false, limitSideWidth = false) { id ->
                        when (id) {
                            BarComponentId.CLOSE -> MacTrafficLightButton(TrafficLightType.CLOSE, window.focused, onClick = closeAction)
                            BarComponentId.MINIMIZE -> MacTrafficLightButton(TrafficLightType.MINIMIZE, window.focused, onClick = minimizeAction)
                            BarComponentId.FULLSCREEN -> MacTrafficLightButton(TrafficLightType.FULLSCREEN, window.focused, onClick = fullscreenAction)
                            BarComponentId.BACK -> HeaderSubtleIconButton(ChromeGlyph.BACK, window.focused, backAction)
                            BarComponentId.ICON -> if (appIcon != null) io.github.lengsukq.opaldesk.ui.DesktopStyledAppIcon(
                                bitmap = appIcon, preserveProfileBadge = window.isSecondaryProfile, contentDescription = window.title,
                                modifier = Modifier.size(16.dp).clip(RoundedCornerShape(4.dp)),
                            )
                            BarComponentId.TITLE -> Row(Modifier.widthIn(max = headerPlan.titleWidthDp.dp), verticalAlignment = Alignment.CenterVertically) {
                    OpalText(
                        text = window.title,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (window.focused) OpalPalette.TextPrimary else OpalPalette.TextSecondary,
                        maxLines = 1,
                    )
                    if (window.isSecondaryProfile) {
                        val badgeText = AppCatalogRepository.formatProfileBadge(ctx, window.profileType, window.userId)
                        val badgeColor = when (io.github.lengsukq.opaldesk.protocol.AppProfileKey.normalizeProfileType(window.profileType, window.userId)) {
                            io.github.lengsukq.opaldesk.protocol.AppProfileKey.PROFILE_CLONE -> OpalPalette.AccentAmber
                            io.github.lengsukq.opaldesk.protocol.AppProfileKey.PROFILE_WORK -> OpalPalette.AccentBlue
                            else -> Color(0xFF8B5CF6)
                        }
                        Spacer(Modifier.width(5.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(badgeColor.copy(alpha = 0.18f))
                                .border(0.6.dp, badgeColor.copy(alpha = 0.55f), RoundedCornerShape(5.dp))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        ) {
                            OpalText(
                                text = badgeText,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = badgeColor,
                                maxLines = 1,
                            )
                        }
                    }
                            }
                            BarComponentId.DPI -> if (onOpenAppDpi != null) HeaderDpiButton(window.focused, onOpenAppDpi)
                            BarComponentId.MORE -> renderMore()
                        }
                    }
                }

            }

            // Hairline separator beneath macOS titlebar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.75.dp)
                    .background(OpalPalette.DividerColor),
            )
            }

            // One mounted surface; fixed render resolutions fit inside the window without stretching.
            Box(Modifier.weight(1f).fillMaxWidth().background(OpalPalette.WindowCanvasBg),
                contentAlignment = Alignment.Center) {
                val aspect = window.contentWidth.coerceAtLeast(1).toFloat() / window.contentHeight.coerceAtLeast(1)
                WindowSurfaceHost(
                    window = window,
                    headerHeightPx = headerHeightPx,
                    onTouchFocusRequested = {
                        BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.FOCUS)
                    },
                    occludedByFullscreen = occludedByFullscreen,
                    resizeCommitToken = resizeCommitToken,
                    resizeCommitShrink = resizeCommitShrink,
                    topCropPreviewDp = topCropPreviewDp,
                    modifier = if (window.renderResolutionPinned) Modifier.aspectRatio(aspect) else Modifier.fillMaxSize(),
                )
            }
        }

        // 8-Way Live GPU Resize Handles (pure GPU frame preview during drag; single atomic VirtualDisplay resize on commit)
        if (!window.isMaximized && !isFullscreen) {
            val onStart = {
                isInteracting = true
                pendingCommitFrame = null
            }
            val onCommit: (WindowRect) -> Unit = { committed ->
                if (committed.width != currentWin.frame.width || committed.height != currentWin.frame.height) {
                    armResizeBridge(
                        shrinking = committed.width < currentWin.frame.width ||
                            committed.height < currentWin.frame.height,
                    )
                }
                liveFrame = committed
                pendingCommitFrame = committed
                isInteracting = false
            }
            val onCancel = {
                pendingCommitFrame = null
                isInteracting = false
                liveFrame = currentWin.frame
            }

            val getFrameCoords = { frameCoords }
            ResizeHandleZone(ResizeEdge.E, Alignment.CenterEnd, Modifier.width(14.dp).height((frameHeightDp - 52.dp).coerceAtLeast(36.dp)), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp, stageArea = stageWorkArea)
            ResizeHandleZone(ResizeEdge.W, Alignment.CenterStart, Modifier.width(14.dp).height((frameHeightDp - 52.dp).coerceAtLeast(36.dp)), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp, stageArea = stageWorkArea)
            ResizeHandleZone(ResizeEdge.S, Alignment.BottomCenter, Modifier.height(14.dp).width((frameWidthDp - 52.dp).coerceAtLeast(36.dp)), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp, stageArea = stageWorkArea)
            ResizeHandleZone(ResizeEdge.N, Alignment.TopCenter, Modifier.height(5.dp).width((frameWidthDp - 180.dp).coerceAtLeast(36.dp)), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp, stageArea = stageWorkArea)
            ResizeHandleZone(ResizeEdge.SE, Alignment.BottomEnd, Modifier.size(26.dp), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, showGrip = true, topBarDp = currentTopBarDp, stageArea = stageWorkArea)
            ResizeHandleZone(ResizeEdge.SW, Alignment.BottomStart, Modifier.size(26.dp), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp, stageArea = stageWorkArea)
            ResizeHandleZone(ResizeEdge.NE, Alignment.TopEnd, Modifier.size(16.dp), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp, stageArea = stageWorkArea)
            ResizeHandleZone(ResizeEdge.NW, Alignment.TopStart, Modifier.size(16.dp), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp, stageArea = stageWorkArea)
        }
    }
}
