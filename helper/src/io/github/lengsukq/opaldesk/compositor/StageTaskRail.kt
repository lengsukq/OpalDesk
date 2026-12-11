package io.github.lengsukq.opaldesk.compositor

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.lengsukq.opaldesk.ui.desktopVerticalScroll
import io.github.lengsukq.opaldesk.ui.desktopHorizontalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.TaskLayoutPresetStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.ui.*

/** Task rail owns visual gestures, measured anchors and preview rendering only. */
@Composable
internal fun StageTaskRail(ui: WorkspaceUiState, scene: CompositorScene, connected: Boolean,
    showPanel: Boolean, railWidthDp: Float, towardRight: Boolean, canvasW: Int, canvasH: Int,
    railTopInsetDp: Float, railBottomInsetDp: Float, railSideInsetDp: Float,
    railRightInsetDp: Float, autoHideRail: Boolean, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val language by AppPrefs.languagePrefFlow.collectAsState()
    val zh = io.github.lengsukq.opaldesk.settings.isDexSettingsZh(language)
    fun label(zhText: String, en: String) = if (zh) zhText else en
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }
    var draggingId by remember { mutableStateOf<Int?>(null) }
    var dragPosition by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current
    val currentState by rememberUpdatedState(ui.stage.groups)
    val currentBusy by rememberUpdatedState(ui.stage.busy)
    val state = ui.stage.groups
    val busy = ui.stage.busy
    // The rail belongs to the desktop, not to the popover stack.
    val inactive = state?.groups.orEmpty().filter { it.id != state?.activeId && it.hasMembers }
    val railVisible = connected && ui.stageRequested && showPanel && state != null
    val topRail = StageWorkspaceLayout.usesTopRail(canvasW, canvasH)
    DisposableEffect(railVisible, topRail) {
        onDispose {
            ui.stage.dropTargets.clear()
            ui.stage.hoverId = null
            ui.stage.railBounds = null
            ui.stage.menuGroupId = null
            draggingId = null
        }
    }
    if (!railVisible) { LaunchedEffect(Unit) { ui.stage.menuGroupId = null; draggingId = null }; return }
    val railWidth = railWidthDp.dp
    val originRef = remember { mutableStateOf(Offset.Zero) }
    val reveal = ui.stage.railRevealed || ui.showAppDrawer || ui.stage.catalogDragging || draggingId != null || ui.stage.hoverId != null || ui.stage.menuGroupId != null
    val activeOverlaps = scene.visibleWindows.any { win ->
        val edge = with(density) { (railWidth + 10.dp).toPx() }
        if (topRail) win.frame.top < with(density) { (railTopInsetDp + StageWorkspaceLayout.TOP_RAIL_HEIGHT_DP).dp.toPx() }
        else if (towardRight) win.frame.right > canvasW - edge else win.frame.left < edge + with(density) { railSideInsetDp.dp.toPx() }
    }
    // A window may intentionally occupy the rail area. Keep a small edge handle
    // available rather than intercepting input over the application.
    val collapsed = (autoHideRail || activeOverlaps) && !reveal
    // Sample the already-mounted textures rather than allocating a second VD/Surface.
    // Bound readbacks across all groups; stop sampling when the rail is hidden.
    val livePreviews = remember { mutableStateMapOf<Int, android.graphics.Bitmap>() }
    val previewIds = inactive.flatMap { group ->
        scene.windows.filter { it.windowId in group.windows }.sortedByDescending { it.zOrder }.take(3)
            .filter { it.stageParked && it.isLive }.map { it.windowId }
    }.distinct()
    val currentMemoryPressure by rememberUpdatedState(scene.memoryPressure)
    LaunchedEffect(previewIds, collapsed) {
        livePreviews.keys.retainAll(previewIds.toSet())
        if (collapsed || previewIds.isEmpty()) return@LaunchedEffect
        var cursor = 0
        var lastSlowLog = -30_000L
        while (true) {
            // TextureView.getBitmap is synchronous with HWUI. Spread the old
            // three-per-200ms budget across separate frames and back off if a
            // readback stalls. Never acquire more textures under memory pressure.
            if (currentMemoryPressure >= 2) {
                kotlinx.coroutines.delay(600L)
                continue
            }
            val started = android.os.SystemClock.uptimeMillis()
            run {
                val id = previewIds[cursor % previewIds.size]
                cursor = (cursor + 1) % previewIds.size
                if (LiveWindowPreviewRegistry.hasRenderedSurface(id)) {
                    LiveWindowPreviewRegistry.captureLivePreview(id, 160)?.let { livePreviews[id] = it }
                }
            }
            val elapsed = android.os.SystemClock.uptimeMillis() - started
            if (elapsed >= 32L && started - lastSlowLog >= 30_000L) {
                lastSlowLog = started
                io.github.lengsukq.opaldesk.diagnostics.OpalLogStore.w("StagePreview", "slow_readback elapsedMs=$elapsed")
            }
            kotlinx.coroutines.delay(StagePreviewSamplingPolicy.nextDelayMs(previewIds.size, elapsed))
        }
    }
    val slide by animateFloatAsState(if (collapsed) 0f else 1f, tween(230, easing = DesktopMotion.Ease), label = "stageRailReveal")
    LaunchedEffect(collapsed) {
        if (collapsed) { ui.stage.dropTargets.clear(); ui.stage.railBounds = null; ui.stage.menuGroupId = null }
    }
    LaunchedEffect(inactive.map { it.id }) {
        ui.stage.dropTargets.keys.retainAll(inactive.map { it.id }.toSet() + StageTaskGroups.NEW_GROUP_TARGET)
    }
    Box(modifier.fillMaxSize().onGloballyPositioned { originRef.value = it.positionInRoot() }) {
        val railAlignment = if (topRail) Alignment.TopCenter else if (towardRight) Alignment.CenterEnd else Alignment.CenterStart
        val railContainer = if (topRail) Modifier.align(railAlignment)
            .padding(top = (railTopInsetDp + 6f).dp, start = (railSideInsetDp + 6f).dp, end = (railRightInsetDp + 6f).dp)
            .fillMaxWidth()
        else Modifier.align(railAlignment)
            .padding(top = (railTopInsetDp + 6f).dp, bottom = (railBottomInsetDp + 6f).dp, start = (if (towardRight) 6f else railSideInsetDp + 6f).dp, end = (if (towardRight) railSideInsetDp + 6f else 6f).dp)
            .width(railWidth)
        Box(railContainer) {
        if (collapsed) {
            Box(
                Modifier.align(railAlignment)
                    .width(if (topRail) 64.dp else 16.dp).height(if (topRail) 16.dp else 64.dp).clip(RoundedCornerShape(8.dp))
                    .background(OpalPalette.GlassSurface)
                    .pointerInput(Unit) { awaitPointerEventScope { while (true) { if (awaitPointerEvent().type == PointerEventType.Enter) ui.stage.railRevealed = true } } }
                    .onTapOrContextAction(onPrimaryTap = { ui.stage.railRevealed = true }, onContextAction = { ui.stage.railRevealed = true }),
                contentAlignment = Alignment.Center
            ) {
                OpalText(if (topRail) "⌄" else if (towardRight) "‹" else "›", fontSize = 16.sp)
            }
        }
        val railContent: @Composable () -> Unit = {
            inactive.forEach { group ->
                key(group.id) {
                    val members = scene.windows.filter { it.windowId in group.windows }.sortedByDescending { it.zOrder }
                    val hovered = ui.stage.hoverId == group.id || (draggingId != null && draggingId != group.id && ui.stage.dropTargets[group.id]?.contains(dragPosition) == true)
                    var origin by remember { mutableStateOf(Offset.Zero) }
                    val scale by animateFloatAsState(if (hovered || draggingId == group.id) 1.06f else 1f, tween(160), label = "stageThumbnailScale")
                    val alpha by animateFloatAsState(if (draggingId == group.id) .45f else 1f, tween(140), label = "stageThumbnailAlpha")
                    Box((if (topRail) Modifier.width(railWidth) else Modifier.fillMaxWidth()).height(82.dp)
                        .onGloballyPositioned {
                            origin = it.positionInRoot()
                            if (!collapsed) ui.stage.dropTargets[group.id] = it.boundsInRoot()
                        }
                        .semantics { contentDescription = group.name }
                        .pointerHoverIcon(PointerIcon.Hand)
                        .onTapOrContextAction(group.id, onPrimaryTap = {
                            if (!collapsed) { ui.stage.menuGroupId = null; ui.stage.railRevealed = false; ui.stage.switchRequest = StageGroupSwitchRequest(group.id) }
                        }, onContextAction = { anchor ->
                            if (!busy && !collapsed) { ui.stage.menuGroupId = if (ui.stage.menuGroupId == group.id) null else group.id; menuAnchor = anchor }
                        })
                        .pointerInput(group.id, collapsed, towardRight, topRail, canvasW, canvasH) {
                            if (collapsed) return@pointerInput
                            detectDragGestures(
                                onDragStart = { local ->
                                    if (!currentBusy) { draggingId = group.id; dragPosition = origin + local; ui.stage.menuGroupId = null }
                                },
                                onDrag = { change, delta ->
                                    if (draggingId == group.id) { change.consume(); dragPosition += delta }
                                },
                                onDragCancel = { draggingId = null },
                                onDragEnd = {
                                    if (draggingId == group.id) {
                                        val latest = currentState
                                        val rail = ui.stage.railBounds
                                        val position = dragPosition
                                        if (latest != null && rail != null && !currentBusy) {
                                            val inward = if (topRail) position.y > rail.bottom + 24.dp.toPx()
                                                else if (towardRight) position.x < rail.left - 24.dp.toPx() else position.x > rail.right + 24.dp.toPx()
                                            val insideCanvas = position.x in 0f..canvasW.toFloat() && position.y in 0f..canvasH.toFloat()
                                            if (inward && insideCanvas) {
                                                ui.stage.mergeRequest = group.id
                                            } else if (rail.contains(position)) {
                                                val target = ui.stage.dropTargets.entries.firstOrNull { it.key != group.id && it.key != StageTaskGroups.NEW_GROUP_TARGET && it.value.contains(position) }?.key
                                                if (target != null) ui.stage.groups = latest.reorderTo(group.id, target)
                                            }
                                        }
                                    }
                                    draggingId = null
                                }
                            )
                        }
                        .graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha },
                        contentAlignment = Alignment.Center
                    ) {
                        val previews = members.take(3).reversed()
                        if (previews.isEmpty()) {
                            Box(Modifier.fillMaxWidth(.82f).height(56.dp).clip(OpalShapes.compact)
                                .border(1.dp, OpalPalette.BorderHairline, OpalShapes.compact), contentAlignment = Alignment.Center) {
                                OpalText(if (group.deferred.isNotEmpty()) group.name else "+", fontSize = if (group.deferred.isNotEmpty()) 12.sp else 24.sp, color = OpalPalette.TextSecondary, maxLines = 2)
                            }
                        }
                        previews.forEachIndexed { index, win ->
                            val shape = OpalShapes.compact
                            val bmp = livePreviews[win.windowId] ?: LiveWindowPreviewRegistry.getCachedPreview(win.windowId)
                            Box(Modifier.fillMaxWidth(.82f).height(56.dp)
                                .offset(x = ((index - previews.lastIndex) * 5).dp, y = ((index - previews.lastIndex) * 5 - 4).dp)
                                .clip(shape).background(OpalPalette.GlassSurface)
                                .border(1.dp, if (hovered) OpalPalette.AccentBlue else OpalPalette.BorderHairline, shape),
                                contentAlignment = Alignment.Center
                            ) {
                                if (bmp != null && !bmp.isRecycled) Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                                else OpalText(win.title.take(16), fontSize = 10.sp, maxLines = 2, modifier = Modifier.padding(4.dp))
                            }
                        }
                        Box(Modifier.align(Alignment.BottomEnd).offset(x = (-4).dp, y = (-2).dp)
                            .size(25.dp).clip(RoundedCornerShape(7.dp)).background(OpalPalette.GlassSurface)
                            .border(1.dp, OpalPalette.BorderHairline, RoundedCornerShape(7.dp)),
                            contentAlignment = Alignment.Center) {
                            val win = members.firstOrNull()
                            val deferred = group.deferred.firstOrNull()
                            val appIcon by produceState<androidx.compose.ui.graphics.ImageBitmap?>(win?.let { AppCatalogRepository.getCachedIcon(it.pkg, it.userId) } ?: deferred?.let { AppCatalogRepository.getCachedIcon(it.pkg, it.userId) }, win?.appKey ?: deferred?.let(StageSlotPolicy::key)) {
                                value = win?.let { AppCatalogRepository.loadAppIconAsync(ctx, it.pkg, it.userId, it.profileType) }
                                    ?: deferred?.let { AppCatalogRepository.loadAppIconAsync(ctx, it.pkg, it.userId) }
                            }
                            if (appIcon != null) DesktopStyledAppIcon(appIcon!!, null, Modifier.size(21.dp))
                            else OpalGlyphIcon(ChromeGlyph.STAGE_MANAGER, size = 15.dp, tint = OpalPalette.TextPrimary)
                        }
                        OpalText(
                            if (members.size == 1) ui.allApps.firstOrNull { it.appKey == members.first().appKey }?.label ?: members.first().title else group.name,
                            fontSize = 10.sp, maxLines = 1,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(start = 4.dp, end = 24.dp),
                            color = OpalPalette.TextPrimary,
                        )
                    }

                }
            }
            // Drag a live window here to split; tapping opens the shared app center.
            // Groups are created only after a real app window appears.
            Box((if (topRail) Modifier.width(42.dp) else Modifier.fillMaxWidth(.72f)).height(34.dp)
                .onGloballyPositioned { if (!collapsed) ui.stage.dropTargets[StageTaskGroups.NEW_GROUP_TARGET] = it.boundsInRoot() }
                .clip(RoundedCornerShape(11.dp))
                .background(if (ui.stage.hoverId == StageTaskGroups.NEW_GROUP_TARGET) OpalPalette.ChipActiveFill else OpalPalette.GlassSurface)
                .semantics { contentDescription = label("新建任务组", "New task group") }
                .pointerHoverIcon(PointerIcon.Hand)
                .onTapOrContextAction(onPrimaryTap = {
                    ui.openStageAppPicker(newGroup = true)
                }, onContextAction = { ui.stage.railRevealed = false }),
                contentAlignment = Alignment.Center) {
                OpalText("+", fontSize = 22.sp, color = OpalPalette.TextSecondary)
            }
            if ((autoHideRail || activeOverlaps) && reveal && !ui.showAppDrawer && !ui.stage.catalogDragging) OpalButton(label = if (topRail) "⌃" else if (towardRight) "›" else "‹", compact = true, filled = false, onClick = { ui.stage.railRevealed = false })
        }
        if (!collapsed || slide > .01f) {
            val railModifier = Modifier.fillMaxWidth().graphicsLayer {
                alpha = slide
                if (topRail) translationY = -(1f - slide) * 82.dp.toPx()
                else translationX = (1f - slide) * railWidth.toPx() * if (towardRight) 1f else -1f
            }.onGloballyPositioned { if (!collapsed) ui.stage.railBounds = it.boundsInRoot() }
            if (topRail) {
                Row(railModifier.height(82.dp).desktopHorizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically) { railContent() }
            } else {
                Column(railModifier.desktopVerticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) { railContent() }
            }
        }
        }
        // A true anchored context menu, outside the rail's narrow layout and scroll bounds.
        val editingGroup = state.groups.firstOrNull { it.id == ui.stage.menuGroupId }
        if (editingGroup != null && !collapsed) {
            val members = scene.windows.filter { it.windowId in editingGroup.windows }
            Box(Modifier.fillMaxSize().zIndex(3f).clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null
            ) { ui.stage.menuGroupId = null })
            val menuWidth = minOf(310.dp, with(density) { (canvasW - 20.dp.toPx()).coerceAtLeast(1f).toDp() })
            val menuHeight = minOf(340.dp, with(density) {
                (canvasH - (railTopInsetDp + railBottomInsetDp + 20f).dp.toPx()).coerceAtLeast(1f).toDp()
            })
            var measuredHeight by remember(editingGroup.id, canvasW, canvasH) { mutableIntStateOf(0) }
            val anchor = menuAnchor - originRef.value
            val (x, y) = CompositorGeometry.computeAnchoredMenuPosition(
                anchor.x.roundToInt(), anchor.y.roundToInt(),
                with(density) { menuWidth.roundToPx() }, measuredHeight.takeIf { it > 0 } ?: with(density) { menuHeight.roundToPx() },
                canvasW, canvasH - with(density) { railBottomInsetDp.dp.roundToPx() }, density.density, railTopInsetDp,
            )
            StageGroupEditor(
                group = editingGroup, appCount = members.size + editingGroup.deferred.size,
                busy = busy, canMerge = !StageCatalogDropPolicy.conflicts(editingGroup, state.active, scene.windows.associate { it.windowId to it.appKey }),
                canSave = members.isNotEmpty(), width = menuWidth, maxHeight = menuHeight,
                onRename = { name -> ui.stage.groups = state.rename(editingGroup.id, name); ui.stage.menuGroupId = null },
                onMerge = { ui.stage.mergeRequest = editingGroup.id; ui.stage.menuGroupId = null },
                onSave = {
                    val saved = TaskLayoutPresetStore.saveCurrentScene(ctx, scene.copy(windows = members.map { win ->
                        if (win.windowId in state.hiddenByStage) win.copy(state = BridgeProtocol.WinState.LIVE, stageParked = false) else win
                    }), { pkg, userId -> ui.allApps.firstOrNull { it.pkg == pkg && it.userId == userId }?.label ?: pkg }, editingGroup.name)
                    Toast.makeText(ctx, if (saved != null) label("已保存任务布局", "Layout saved") else label("没有可保存的窗口", "No windows to save"), Toast.LENGTH_SHORT).show()
                    ui.stage.menuGroupId = null
                },
                onDismiss = { ui.stage.menuGroupId = null },
                modifier = Modifier.offset { IntOffset(x, y) }.zIndex(4f).onGloballyPositioned { measuredHeight = it.size.height },
            )
        }
        val dragged = draggingId?.let { id -> state.groups.firstOrNull { it.id == id } }
        if (dragged != null) {
            val win = scene.windows.filter { it.windowId in dragged.windows }.maxByOrNull { it.zOrder }
            val bmp = win?.let { livePreviews[it.windowId] ?: LiveWindowPreviewRegistry.getCachedPreview(it.windowId) }
            val width = 96.dp
            val height = 64.dp
            Box(Modifier.offset {
                val local = dragPosition - originRef.value
                IntOffset((local.x - width.toPx()/2f).roundToInt(), (local.y - height.toPx()/2f).roundToInt())
            }.size(width, height).zIndex(2f)
                .liquidGlassSurface(OpalShapes.compact, elevation = 12.dp)
                .border(1.dp, OpalPalette.AccentBlue, OpalShapes.compact), contentAlignment = Alignment.Center) {
                if (bmp != null && !bmp.isRecycled) Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize().clip(OpalShapes.compact), contentScale = ContentScale.Fit)
                else OpalText(dragged.name, fontSize = 10.sp, modifier = Modifier.padding(5.dp))
            }
        }
    }
}
