package io.github.lengsukq.opaldesk.compositor

import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.WindowTrafficLightCluster
import io.github.lengsukq.opaldesk.ui.WindowTrafficLightPolicy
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
    topCropPreviewDp: Int? = null,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val densityVal = density.density
    val currentWin by rememberUpdatedState(window)
    val currentWindowInteraction by rememberUpdatedState(onWindowInteraction)
    val currentDockInsetDp by rememberUpdatedState(dockInsetDp)
    val currentTopBarDp by rememberUpdatedState(topBarDp)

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
            window.isMaximized -> 8.dp
            else -> 14.dp
        },
    )
    val borderColor = if (window.focused) OpalPalette.BorderFocused else OpalPalette.BorderHairline
    val headerBg = if (window.focused) OpalPalette.GlassHeaderFocused else OpalPalette.GlassHeaderUnfocused
    val appIcon = remember(window.appKey) {
        AppCatalogRepository.getAppIcon(ctx, window.pkg, window.userId, window.profileType)
    }

    val frameWidthDp = with(density) { activeFrame.width.coerceAtLeast(220).toDp() }
    val frameHeightDp = with(density) { activeFrame.height.coerceAtLeast(220).toDp() }
    val headerHeightPx = if (isFullscreen) 0 else with(density) { CompositorGeometry.HEADER_HEIGHT_DP.dp.roundToPx() }
    val showInlineDpi = WindowHeaderPolicy.showInlineDpi(frameWidthDp.value)
    val swapHeaderButtons by AppPrefs.swapWindowHeaderButtonsFlow.collectAsState()

    var frameCoords by remember(window.windowId) { mutableStateOf<LayoutCoordinates?>(null) }

    Box(
        modifier = modifier
            .offset { IntOffset(activeFrame.left, activeFrame.top) }
            .size(width = frameWidthDp, height = frameHeightDp)
            .onGloballyPositioned { frameCoords = it }
            // Focus immediately on initial press (zero double-tap delay, zero 120Hz hover churn) and absorb
            // any leftover unconsumed pointer event on the bottom-up Main pass (NEVER Final, which is
            // top-down and would cancel AndroidView TextureView ACTION_MOVE drags/scrolls!).
            .pointerInput(window.windowId, "focus_and_shield") {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    currentWindowInteraction()
                    if (!currentWin.focused) {
                        val pt = down.position
                        val occluded = CompositorGeometry.isPointOccludedByHigherWindow(
                            target = currentWin,
                            canvasX = currentWin.frame.left + pt.x,
                            canvasY = currentWin.frame.top + pt.y,
                            visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                        )
                        if (!occluded) {
                            BridgeClient.sendWindowActionAsync(currentWin.windowId, BridgeProtocol.WinAction.FOCUS)
                        }
                    }
                    // Main pass runs bottom-up (children first, then parent): safely absorbs clicks
                    // on empty chrome without interfering with AndroidView(TextureView) scrolling!
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Main)
                        ev.changes.forEach { if (!it.isConsumed) it.consume() }
                        if (ev.changes.all { !it.pressed }) break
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(CompositorGeometry.HEADER_HEIGHT_DP.dp)
                    .background(headerBg)
                    .onGloballyPositioned { titleCoords = it }
                    .pointerInput(window.windowId, canvasW, canvasH) {
                        var lastTapMs = 0L
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = true)
                            val startRoot = titleCoords?.localToRoot(down.position) ?: down.position
                            val slop = viewConfiguration.touchSlop
                            var dragging = false
                            var startFrame = currentWin.frame
                            var lastLive = startFrame
                            var activeSnap: String? = null
                            var committed = false

                            try {
                                while (true) {
                                    val ev = awaitPointerEvent(PointerEventPass.Main)
                                    val change = ev.changes.firstOrNull { it.id == down.id }
                                        ?: ev.changes.firstOrNull()
                                        ?: break
                                    val curRoot = titleCoords?.localToRoot(change.position) ?: change.position
                                    val dx = curRoot.x - startRoot.x
                                    val dy = curRoot.y - startRoot.y

                                    if (!dragging && change.pressed && hypot(dx, dy) >= slop) {
                                        dragging = true
                                        isInteracting = true
                                        pendingCommitFrame = null
                                        activeSnap = null
                                        startFrame = if (currentWin.presentation != BridgeProtocol.Presentation.FLOATING) {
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
                                            currentWin.frame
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
                                            lastLive = next
                                            liveFrame = next

                                            val snap = CompositorGeometry.detectSnapPresentation(
                                                curRoot.x.roundToInt().coerceIn(0, canvasW),
                                                curRoot.y.roundToInt().coerceIn(0, canvasH),
                                                canvasW,
                                                canvasH,
                                                densityVal,
                                                currentTopBarDp,
                                            )
                                            activeSnap = snap
                                            onSnapPreviewChanged(
                                                snap?.let {
                                                    CompositorGeometry.computeSnapPreviewRect(
                                                        it, canvasW, canvasH, densityVal, currentDockInsetDp, currentTopBarDp,
                                                    )
                                                },
                                            )
                                        } else {
                                            change.consume()
                                            val snap = activeSnap
                                            val finalFrame = if (snap != null) {
                                                CompositorGeometry.computeSnapPreviewRect(
                                                    snap, canvasW, canvasH, densityVal, currentDockInsetDp, currentTopBarDp,
                                                )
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
                                            BridgeClient.updateWindowFrameAsync(
                                                windowId = currentWin.windowId,
                                                left = finalFrame.left,
                                                top = finalFrame.top,
                                                right = finalFrame.right,
                                                bottom = finalFrame.bottom,
                                                presentation = snap ?: BridgeProtocol.Presentation.FLOATING,
                                            )
                                            break
                                        }
                                    } else if (!change.pressed) {
                                        if (!change.isConsumed) {
                                            val now = SystemClock.uptimeMillis()
                                            if (now - lastTapMs <= 280L) {
                                                lastTapMs = 0L
                                                armResizeBridge(shrinking = currentWin.isMaximized || currentWin.isFullscreen)
                                                BridgeClient.sendWindowActionAsync(
                                                    currentWin.windowId,
                                                    BridgeProtocol.WinAction.TOGGLE_MAXIMIZE,
                                                )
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
                                onSnapPreviewChanged(null)
                                if (dragging && !committed) {
                                    pendingCommitFrame = null
                                    liveFrame = currentWin.frame
                                }
                                isInteracting = false
                            }
                        }
                    }
                    .padding(horizontal = 10.dp),
            ) {
                val pinnedIds by io.github.lengsukq.opaldesk.protocol.OpalWindowPinStore.pinnedIdsFlow.collectAsState()
                val isPinned = pinnedIds.contains(window.windowId)
                val renderTrafficLights: @Composable () -> Unit = {
                    WindowTrafficLightCluster(
                        focused = window.focused,
                        isFullscreen = window.isFullscreen,
                        rightAligned = swapHeaderButtons,
                        onClose = {
                            BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.CLOSE)
                        },
                        onMinimize = {
                            BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.MINIMIZE)
                        },
                        onToggleFullscreen = {
                            armResizeBridge(shrinking = WindowTrafficLightPolicy.shouldArmShrinkOnFullscreenToggle(window.isFullscreen))
                            BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.TOGGLE_FULLSCREEN)
                        },
                    )
                }
                val renderUtilityButtons: @Composable () -> Unit = {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (showInlineDpi && onOpenAppDpi != null) {
                            HeaderDpiButton(focused = window.focused, onClick = onOpenAppDpi)
                        }
                        HeaderMoreButton(focused = window.focused) { anchor ->
                            val actions = buildList {
                                if (!showInlineDpi && onOpenAppDpi != null) {
                                    add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.taskbar_ctx_custom_dpi), icon = WindowMenuIcon.DPI, run = onOpenAppDpi))
                                }
                                add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.window_header_pin), selected = isPinned, icon = WindowMenuIcon.PIN) {
                                    io.github.lengsukq.opaldesk.protocol.OpalWindowPinStore.toggle(currentWin.windowId)
                                })
                                fun snap(presentation: String) {
                                    val rect = CompositorGeometry.computeSnapPreviewRect(
                                        presentation, canvasW, canvasH, densityVal, currentDockInsetDp, currentTopBarDp,
                                    )
                                    armResizeBridge(shrinking = rect.width < currentWin.frame.width || rect.height < currentWin.frame.height)
                                    BridgeClient.updateWindowFrameAsync(currentWin.windowId, rect.left, rect.top, rect.right, rect.bottom, presentation)
                                }
                                add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.taskbar_ctx_snap_left), icon = WindowMenuIcon.SNAP_LEFT) {
                                    snap(BridgeProtocol.Presentation.SNAP_LEFT)
                                })
                                add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.taskbar_ctx_snap_right), icon = WindowMenuIcon.SNAP_RIGHT) {
                                    snap(BridgeProtocol.Presentation.SNAP_RIGHT)
                                })
                                add(WindowHeaderAction(ctx.getString(if (window.isMaximized)
                                    io.github.lengsukq.opaldesk.R.string.taskbar_ctx_restore_size else io.github.lengsukq.opaldesk.R.string.taskbar_ctx_maximize), icon = if (window.isMaximized) WindowMenuIcon.RESTORE else WindowMenuIcon.MAXIMIZE) {
                                    armResizeBridge(shrinking = currentWin.isMaximized)
                                    BridgeClient.sendWindowActionAsync(currentWin.windowId, BridgeProtocol.WinAction.TOGGLE_MAXIMIZE)
                                })
                                listOf(
                                    Triple(BridgeProtocol.Profile.DESKTOP, BridgeProtocol.WinAction.SET_PROFILE_DESKTOP, io.github.lengsukq.opaldesk.R.string.window_profile_desktop),
                                    Triple(BridgeProtocol.Profile.TABLET, BridgeProtocol.WinAction.SET_PROFILE_TABLET, io.github.lengsukq.opaldesk.R.string.window_profile_tablet),
                                    Triple(BridgeProtocol.Profile.PORTRAIT, BridgeProtocol.WinAction.SET_PROFILE_PORTRAIT, io.github.lengsukq.opaldesk.R.string.window_profile_portrait),
                                ).forEachIndexed { index, (profile, command, label) ->
                                    add(WindowHeaderAction(ctx.getString(label), selected = window.profileCode == profile, dividerBefore = index == 0, icon = when (profile) {
                                        BridgeProtocol.Profile.DESKTOP -> WindowMenuIcon.DESKTOP
                                        BridgeProtocol.Profile.TABLET -> WindowMenuIcon.TABLET
                                        else -> WindowMenuIcon.PHONE
                                    }) {
                                        if (currentWin.profileCode != profile) {
                                            armResizeBridge(shrinking = true)
                                            BridgeClient.sendWindowActionAsync(currentWin.windowId, command)
                                        }
                                    })
                                }
                                add(WindowHeaderAction(ctx.getString(io.github.lengsukq.opaldesk.R.string.window_header_reload), dividerBefore = true, icon = WindowMenuIcon.RELOAD) {
                                    BridgeClient.sendWindowActionAsync(currentWin.windowId, BridgeProtocol.WinAction.RELOAD_APP)
                                })

                            }
                            onOpenHeaderMenu(WindowHeaderMenuRequest(window.windowId, anchor, actions))
                        }
                    }
                }

                // Left cluster: traffic lights and Back, or Back and utility controls when swapped.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (!swapHeaderButtons) {
                        renderTrafficLights()
                        Spacer(Modifier.width(5.dp))
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(14.dp)
                                .background(OpalPalette.DividerColor),
                        )
                        Spacer(Modifier.width(3.dp))
                        HeaderSubtleIconButton(glyph = ChromeGlyph.BACK, focused = window.focused) {
                            BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.SEND_BACK)
                        }
                    } else {
                        HeaderSubtleIconButton(glyph = ChromeGlyph.BACK, focused = window.focused) {
                            BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.SEND_BACK)
                        }
                        Spacer(Modifier.width(3.dp))
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(14.dp)
                                .background(OpalPalette.DividerColor),
                        )
                        Spacer(Modifier.width(5.dp))
                        renderUtilityButtons()
                    }
                }

                // Flexible Centered App Icon + Title (physically isolated between left & right clusters)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (appIcon != null) {
                        Image(
                            bitmap = appIcon,
                            contentDescription = window.title,
                            modifier = Modifier
                                .size(16.dp)
                                .clip(RoundedCornerShape(4.dp)),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    if (WindowHeaderPolicy.showTitle(frameWidthDp.value)) {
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
                }

                // Right cluster: DPI / More, or traffic lights when swapped.
                if (!swapHeaderButtons) {
                    renderUtilityButtons()
                } else {
                    renderTrafficLights()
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

            // Live VirtualDisplay TextureView Surface Host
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
                modifier = Modifier.weight(1f),
            )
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
            ResizeHandleZone(ResizeEdge.E, Alignment.CenterEnd, Modifier.width(14.dp).height((frameHeightDp - 52.dp).coerceAtLeast(36.dp)), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp)
            ResizeHandleZone(ResizeEdge.W, Alignment.CenterStart, Modifier.width(14.dp).height((frameHeightDp - 52.dp).coerceAtLeast(36.dp)), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp)
            ResizeHandleZone(ResizeEdge.S, Alignment.BottomCenter, Modifier.height(14.dp).width((frameWidthDp - 52.dp).coerceAtLeast(36.dp)), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp)
            ResizeHandleZone(ResizeEdge.N, Alignment.TopCenter, Modifier.height(5.dp).width((frameWidthDp - 180.dp).coerceAtLeast(36.dp)), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp)
            ResizeHandleZone(ResizeEdge.SE, Alignment.BottomEnd, Modifier.size(26.dp), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, showGrip = true, topBarDp = currentTopBarDp)
            ResizeHandleZone(ResizeEdge.SW, Alignment.BottomStart, Modifier.size(26.dp), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp)
            ResizeHandleZone(ResizeEdge.NE, Alignment.TopEnd, Modifier.size(16.dp), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp)
            ResizeHandleZone(ResizeEdge.NW, Alignment.TopStart, Modifier.size(16.dp), currentWin, headerHeightPx, getFrameCoords, canvasW, canvasH, densityVal, onStart, { liveFrame = it }, onCommit, onCancel, topBarDp = currentTopBarDp)
        }
    }
}
