package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.ui.OpalShapes

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import io.github.lengsukq.opaldesk.ui.desktopMouseWheel
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.ProfileConfigCodec
import io.github.lengsukq.opaldesk.prefs.SavedTaskLayoutPreset
import io.github.lengsukq.opaldesk.prefs.TaskLayoutPresetCodec
import io.github.lengsukq.opaldesk.prefs.TaskLayoutPresetStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import io.github.lengsukq.opaldesk.restoreLayoutWindowsAsync
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalGlyphButton
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalLiquidGlassScrimBackdrop
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * State-wired Mission Control (调度中心) host bridging window overview actions with the
 * streamlined Control Center workspace utilities (profile slots, tiling, DPI, IME, shortcuts, Guide, Console, Exit).
 */
@Composable
internal fun WorkspaceExposeHost(
    ui: WorkspaceUiState,
    canvasW: Int,
    canvasH: Int,
    densityVal: Float,
    effectiveDockInsetDp: Float,
    effectiveTopBarDp: Float = io.github.lengsukq.opaldesk.protocol.CompositorGeometry.TOP_BAR_DP,
    isCompactWidth: Boolean,
    onOpenConsole: () -> Unit,
    presentation: ExposeOverviewPresentation,
) {
    val ctx = LocalContext.current
    val scene by BridgeClient.sceneFlow.collectAsState()
    val taskPresets by TaskLayoutPresetStore.presetsFlow.collectAsState()
    var showMoreTiling by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { TaskLayoutPresetStore.hydrate(ctx) }

    val resolveAppLabel: (String, Int) -> String = remember(scene.windows, ui.allApps) {
        { pkg, userId ->
            ui.allApps.firstOrNull { it.pkg == pkg && it.userId == userId }?.label
                ?: scene.windows.firstOrNull { it.pkg == pkg && it.userId == userId }
                    ?.title?.trim()?.takeIf { it.isNotEmpty() && it != pkg }
                ?: pkg.substringAfterLast('.').ifEmpty { pkg }
        }
    }
    val suggestedTaskName = remember(scene.windows, ui.allApps) {
        TaskLayoutPresetCodec.buildDefaultPresetName(
            windows = ProfileConfigCodec.captureSceneLayoutWindows(scene),
            resolveAppLabel = resolveAppLabel,
        )
    }

    ExposeWindowSwitcherOverlay(
        windows = scene.windows,
        stageMode = ui.stageRequested,
        layoutWindowCount = WorkspaceWindowActions.tilingWindowCount(scene, ui),
        isOpen = ui.showExposeOverview,
        presentation = presentation,
        motion = ui.exposeMotion,
        canvasW = canvasW,
        canvasH = canvasH,
        isCompactWidth = isCompactWidth,
        showTools = ui.showExposeTools,
        showMoreTiling = showMoreTiling,
        taskPresets = taskPresets,
        suggestedTaskName = suggestedTaskName,
        onToggleTools = { ui.showExposeTools = !ui.showExposeTools },
        onToggleMoreTiling = { showMoreTiling = !showMoreTiling },
        onSaveTaskLayout = { customName ->
            val saved = TaskLayoutPresetStore.saveCurrentScene(ctx, scene, resolveAppLabel, customName)
            if (saved != null) {
                Toast.makeText(
                    ctx,
                    ctx.getString(R.string.workspace_task_layout_saved_toast, saved.name, saved.windows.size),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        },
        onRestoreTaskLayout = { preset ->
            ui.closeExposeOverview()
            Toast.makeText(
                ctx,
                ctx.getString(R.string.workspace_task_layout_restoring_toast, preset.name, preset.windows.size),
                Toast.LENGTH_SHORT,
            ).show()
            BridgeClient.restoreLayoutWindowsAsync(
                windows = preset.windows,
                canvasW = canvasW,
                canvasH = canvasH,
            )
        },
        onDeleteTaskLayout = { preset ->
            TaskLayoutPresetStore.deletePreset(ctx, preset.id)
            Toast.makeText(
                ctx,
                ctx.getString(R.string.workspace_task_layout_deleted_toast, preset.name),
                Toast.LENGTH_SHORT,
            ).show()
        },
        onSelectWindow = { win ->
            ui.closeExposeOverview()
            WorkspaceWindowActions.focus(ui, win)
        },
        onCloseWindow = { win ->
            BridgeClient.sendWindowActionAsync(win.windowId, BridgeProtocol.WinAction.CLOSE)
        },
        onMinimizeAll = {
            ui.closeExposeOverview()
            WorkspaceWindowActions.minimizeAll(scene, ui)
        },
        onCloseAll = {
            ui.closeExposeOverview()
            WorkspaceWindowActions.closeAll(scene, ui, removeTasks = true)
        },
        onApplyTilingLayout = { layout ->
            ui.closeExposeOverview()
            applyWindowTilingLayout(layout, scene, canvasW, canvasH, densityVal, effectiveDockInsetDp, effectiveTopBarDp, ui)
        },
        onOpenDpiSettings = {
            ui.closeExposeOverview()
            ui.showDpiPopover = true
        },
        onOpenImeSettings = {
            ui.closeExposeOverview()
            ui.showImePopover = true
        },
        onOpenKeyboardShortcuts = {
            ui.closeExposeOverview()
            ui.showShortcutsPopover = true
        },
        onOpenGuide = {
            ui.closeExposeOverview()
            ui.showFeatureGuide = true
        },
        onOpenConsole = {
            ui.closeExposeOverview()
            onOpenConsole()
        },
        onExitDesktop = {
            ui.closeExposeOverview()
            ui.showExitSlotModal = true
        },
        onDismiss = { ui.closeExposeOverview() },
    )
}

/**
 * macOS Mission Control / Liquid Glass multi-window overview & workspace tools overlay.
 */
@Composable
internal fun ExposeWindowSwitcherOverlay(
    windows: List<CompositorWindow>,
    stageMode: Boolean,
    layoutWindowCount: Int,
    isOpen: Boolean,
    presentation: ExposeOverviewPresentation,
    motion: ExposeMotionState,
    canvasW: Int,
    canvasH: Int,
    isCompactWidth: Boolean = false,
    showTools: Boolean = false,
    showMoreTiling: Boolean = false,
    taskPresets: List<SavedTaskLayoutPreset> = emptyList(),
    suggestedTaskName: String = "",
    onToggleTools: () -> Unit = {},
    onToggleMoreTiling: () -> Unit = {},
    onSaveTaskLayout: (String) -> Unit = {},
    onRestoreTaskLayout: (SavedTaskLayoutPreset) -> Unit = {},
    onDeleteTaskLayout: (SavedTaskLayoutPreset) -> Unit = {},
    onSelectWindow: (CompositorWindow) -> Unit,
    onCloseWindow: (CompositorWindow) -> Unit,
    onMinimizeAll: () -> Unit,
    onCloseAll: () -> Unit,
    onApplyTilingLayout: (WindowTilingLayout) -> Unit = {},
    onOpenDpiSettings: () -> Unit = {},
    onOpenImeSettings: () -> Unit = {},
    onOpenKeyboardShortcuts: () -> Unit = {},
    onOpenGuide: () -> Unit = {},
    onOpenConsole: () -> Unit = {},
    onExitDesktop: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val dismissInteraction = remember { MutableInteractionSource() }
    val headerPx = with(LocalDensity.current) { CompositorGeometry.HEADER_HEIGHT_DP.dp.toPx() }
    // Freeze the empty/list branch during retirement if the invoked action closes every window.
    val lastHadWindows = remember { mutableStateOf(windows.isNotEmpty()) }
    androidx.compose.runtime.SideEffect { if (isOpen) lastHadWindows.value = windows.isNotEmpty() }
    val hasWindows = if (isOpen) windows.isNotEmpty() else lastHadWindows.value
    Box(Modifier.fillMaxSize().onGloballyPositioned { motion.origin = it.positionInRoot() }) {
        if (presentation.hasChrome(isOpen)) {
            // Only the background owns the dismiss target. Remove it on close so the
            // retiring overview cannot swallow a Dock click or a gesture on the desktop.
            val dismiss = if (!isOpen) Modifier else Modifier.clickable(
                interactionSource = dismissInteraction, indication = null, onClick = onDismiss,
            )
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().then(dismiss).graphicsLayer {
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                    alpha = presentation.progress
                }) { OpalLiquidGlassScrimBackdrop() }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 1160.dp)
                        .align(Alignment.TopCenter)
                        .padding(
                            horizontal = if (isCompactWidth) 14.dp else 32.dp,
                            vertical = if (isCompactWidth) 18.dp else 30.dp,
                        ),
                ) {
                    // Record just the header, task strip and optional tools, never the desktop.
                    ExposePanel(isOpen, presentation, Modifier.fillMaxWidth(), chrome = true) {
                        Column {
                            ExposeCommandHeader(
                                windowCount = windows.size,
                                stageMode = stageMode,
                                isCompactWidth = isCompactWidth,
                                showTools = showTools,
                                onToggleTools = onToggleTools,
                                onMinimizeAll = onMinimizeAll,
                                onCloseAll = onCloseAll,
                                onDismiss = onDismiss,
                            )

                            Spacer(Modifier.height(if (isCompactWidth) 10.dp else 12.dp))
                            ExposeTaskLayoutsStrip(
                                openWindowCount = windows.size,
                                suggestedSaveName = suggestedTaskName,
                                presets = taskPresets,
                                isCompactWidth = isCompactWidth,
                                onSaveCurrentLayout = onSaveTaskLayout,
                                onRestorePreset = onRestoreTaskLayout,
                                onDeletePreset = onDeleteTaskLayout,
                            )

                            AnimatedVisibility(
                                visible = showTools,
                                enter = fadeIn(tween(180)) + expandVertically(tween(220, easing = FastOutSlowInEasing)),
                                exit = fadeOut(tween(140)) + shrinkVertically(tween(170, easing = FastOutSlowInEasing)),
                            ) {
                                Column {
                                    Spacer(Modifier.height(if (isCompactWidth) 10.dp else 14.dp))
                                    ExposeWorkspaceToolsPanel(
                                        totalWindows = layoutWindowCount,
                                        canvasW = canvasW,
                                        canvasH = canvasH,
                                        isCompactWidth = isCompactWidth,
                                        showMoreTiling = showMoreTiling,
                                        onToggleMoreTiling = onToggleMoreTiling,
                                        onApplyTilingLayout = onApplyTilingLayout,
                                        onOpenDpiSettings = onOpenDpiSettings,
                                        onOpenImeSettings = onOpenImeSettings,
                                        onOpenKeyboardShortcuts = onOpenKeyboardShortcuts,
                                        onOpenGuide = onOpenGuide,
                                        onOpenConsole = onOpenConsole,
                                        onExitDesktop = onExitDesktop,
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(if (isCompactWidth) 14.dp else 18.dp))
                    if (!hasWindows) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            ExposePanel(isOpen, presentation, chrome = true) {
                                Column(
                                    modifier = Modifier
                                        .widthIn(max = 340.dp)
                                        .liquidGlassSurface(
                                            shape = RoundedCornerShape(24.dp),
                                            fill = OpalPalette.LiquidPopoverFill,
                                            rim = OpalPalette.LiquidGlassRim,
                                            elevation = 20.dp,
                                        )
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            onClick = {},
                                        )
                                        .padding(horizontal = 28.dp, vertical = 24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(46.dp)
                                            .clip(CircleShape)
                                            .background(OpalPalette.ChipFill)
                                            .border(0.8.dp, OpalPalette.BorderHairline, CircleShape),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        OpalGlyphIcon(
                                            glyph = ChromeGlyph.EXPOSE,
                                            tint = OpalPalette.AccentBlue,
                                            size = 21.dp,
                                        )
                                    }
                                    Spacer(Modifier.height(12.dp))
                                    OpalText(
                                        text = stringResource(R.string.workspace_expose_empty),
                                        color = OpalPalette.TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    if (!showTools) {
                                        Spacer(Modifier.height(14.dp))
                                        ExposeToolsToggleButton(
                                            expanded = false,
                                            onClick = onToggleTools,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        // The input/scroll tree is unplaced on dismissal. Replay only its
                        // last viewport display list, never a desktop capture or live Surface.
                        ExposePanel(isOpen, presentation, maskInRoot = motion.returnPreviewInRoot) {
                            val gridState = rememberLazyGridState()
                            LazyVerticalGrid(
                                state = gridState,
                                modifier = Modifier.desktopMouseWheel(gridState),
                                columns = GridCells.Adaptive(minSize = if (isCompactWidth) 180.dp else 276.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                contentPadding = PaddingValues(bottom = 24.dp),
                            ) {
                                items(windows, key = { it.windowId }) { win ->
                                    ExposeWindowCard(
                                        win = win,
                                        isCompactWidth = isCompactWidth,
                                        isOpen = isOpen,
                                        motion = motion,
                                        headerPx = headerPx,
                                        animatePreview = presentation.animationsEnabled,
                                        onSelect = { if (isOpen) onSelectWindow(win) },
                                        onClose = { if (isOpen) onCloseWindow(win) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (presentation.animationsEnabled) ExposeMotionLayer(motion)
        else LaunchedEffect(motion) { motion.clear() }
    }
}

@Composable
private fun ExposeCommandHeader(
    windowCount: Int,
    stageMode: Boolean,
    isCompactWidth: Boolean,
    showTools: Boolean,
    onToggleTools: () -> Unit,
    onMinimizeAll: () -> Unit,
    onCloseAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .liquidGlassSurface(
                shape = RoundedCornerShape(20.dp),
                fill = OpalPalette.LiquidPopoverFill,
                rim = OpalPalette.LiquidGlassRim,
                elevation = 20.dp,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .padding(horizontal = if (isCompactWidth) 14.dp else 18.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(if (isCompactWidth) 10.dp else 0.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(OpalPalette.AccentBlue.copy(alpha = 0.16f))
                        .border(0.8.dp, OpalPalette.AccentBlue.copy(alpha = 0.35f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    OpalGlyphIcon(
                        glyph = ChromeGlyph.EXPOSE,
                        tint = OpalPalette.AccentBlue,
                        size = 16.dp,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    OpalText(
                        text = stringResource(R.string.workspace_expose_title),
                        fontSize = if (isCompactWidth) 15.sp else 17.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                    OpalText(
                        text = stringResource(R.string.workspace_expose_sub, windowCount),
                        fontSize = 11.sp,
                        color = OpalPalette.TextSecondary,
                        maxLines = 1,
                    )
                }
            }
            if (!isCompactWidth) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ExposeToolsToggleButton(expanded = showTools, onClick = onToggleTools)
                    if (windowCount > 0) {
                        OpalButton(
                            label = stringResource(if (stageMode) R.string.stage_minimize_group else R.string.taskbar_cc_minimize_all),
                            filled = false,
                            compact = true,
                            onClick = onMinimizeAll,
                        )
                        OpalButton(
                            label = stringResource(if (stageMode) R.string.stage_close_group else R.string.workspace_expose_close_all),
                            accent = OpalPalette.AccentDanger,
                            filled = false,
                            compact = true,
                            onClick = onCloseAll,
                        )
                    }
                    OpalGlyphButton(glyph = ChromeGlyph.CLOSE, size = 28.dp) {
                        onDismiss()
                    }
                }
            } else {
                OpalGlyphButton(glyph = ChromeGlyph.CLOSE, size = 28.dp) {
                    onDismiss()
                }
            }
        }
        if (isCompactWidth) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ExposeToolsToggleButton(expanded = showTools, onClick = onToggleTools)
                if (windowCount > 0) {
                    OpalButton(
                        label = stringResource(if (stageMode) R.string.stage_minimize_group else R.string.taskbar_cc_minimize_all),
                        filled = false,
                        compact = true,
                        onClick = onMinimizeAll,
                    )
                    OpalButton(
                        label = stringResource(if (stageMode) R.string.stage_close_group else R.string.workspace_expose_close_all),
                        accent = OpalPalette.AccentDanger,
                        filled = false,
                        compact = true,
                        onClick = onCloseAll,
                    )
                }
            }
        }
    }
}

@Composable
private fun ExposeToolsToggleButton(
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val pillShape = OpalShapes.capsule
    val tint = if (expanded) OpalPalette.AccentBlue else OpalPalette.TextPrimary
    Row(
        modifier = Modifier
            .clip(pillShape)
            .background(
                if (expanded) OpalPalette.AccentBlue.copy(alpha = 0.18f) else OpalPalette.ChipActiveFill,
            )
            .border(
                width = if (expanded) 1.dp else 0.75.dp,
                color = if (expanded) OpalPalette.AccentBlue.copy(alpha = 0.65f) else OpalPalette.BorderSubtle,
                shape = pillShape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OpalGlyphIcon(glyph = ChromeGlyph.TILE_LEFT, tint = tint, size = 13.dp)
        OpalText(
            text = stringResource(
                if (expanded) R.string.workspace_expose_tools_close else R.string.workspace_expose_tools_open,
            ),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            maxLines = 1,
        )
        OpalGlyphIcon(
            glyph = if (expanded) ChromeGlyph.CHEVRON_UP else ChromeGlyph.CHEVRON_DOWN,
            tint = tint,
            size = 11.dp,
        )
    }
}

@Composable
private fun ExposeWindowCard(
    win: CompositorWindow,
    isCompactWidth: Boolean,
    isOpen: Boolean,
    motion: ExposeMotionState,
    headerPx: Float,
    animatePreview: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    val isDark = OpalPalette.isDark
    var icon by remember(win.appKey) { mutableStateOf(AppCatalogRepository.getCachedIcon(win.pkg, win.userId)) }
    val displayTitle = rememberWindowAppTitle(win)
    LaunchedEffect(win.appKey) {
        if (icon == null) {
            icon = AppCatalogRepository.loadAppIconAsync(ctx, win.pkg, win.userId, win.profileType)
        }
    }
    var previewBmp by remember(win.windowId) { mutableStateOf<Bitmap?>(LiveWindowPreviewRegistry.getCachedPreview(win.windowId)) }
    LaunchedEffect(win.windowId, win.snapshotVersion, isOpen) {
        if (!isOpen) return@LaunchedEffect
        val liveSnap = LiveWindowPreviewRegistry.captureLivePreview(win.windowId)
        previewBmp = if (liveSnap != null && !liveSnap.isRecycled) {
            liveSnap
        } else {
            withContext(Dispatchers.IO) {
                BridgeClient.fetchWindowSnapshotBitmap(win.windowId, win.snapshotVersion)
            } ?: LiveWindowPreviewRegistry.getCachedPreview(win.windowId)
        }
    }

    var previewBounds by remember(win.windowId) { mutableStateOf<Rect?>(null) }
    DisposableEffect(win.windowId) { onDispose { motion.cancelEntry(win.windowId) } }
    LaunchedEffect(isOpen, animatePreview, previewBmp, previewBounds) {
        val bitmap = previewBmp
        val bounds = previewBounds
        if (isOpen && animatePreview && bitmap != null && bounds != null) motion.enter(win, bitmap, bounds, headerPx)
    }
    val stateLabel = when {
        win.isMinimized -> stringResource(R.string.workspace_win_minimized)
        win.isHibernated -> stringResource(R.string.workspace_win_hibernated)
        win.focused -> stringResource(R.string.workspace_win_active)
        else -> stringResource(R.string.workspace_win_live)
    }
    val stateDotColor = when {
        win.focused -> OpalPalette.AccentBlue
        win.isMinimized -> OpalPalette.AccentAmber
        win.isHibernated -> OpalPalette.TextMuted
        else -> Color(0xFF34C759)
    }
    val cardShape = OpalShapes.card
    val previewShape = OpalShapes.control
    val badgeBg = if (isDark) Color(0xB30D1320) else Color(0xDCF7FAFF)
    val badgeBorder = if (isDark) Color.White.copy(alpha = 0.18f) else Color(0x300F172A)
    val badgeText = if (isDark) Color.White.copy(alpha = 0.92f) else Color(0xFF0F172A)

    Column(
        modifier = Modifier
            .liquidGlassSurface(
                shape = cardShape,
                fill = OpalPalette.LiquidPopoverFill,
                rim = OpalPalette.LiquidGlassRim,
                elevation = if (win.focused) 8.dp else 4.dp,
            )
            .then(
                if (win.focused) {
                    Modifier.border(
                        width = 1.6.dp,
                        color = OpalPalette.AccentBlue.copy(alpha = 0.55f),
                        shape = cardShape,
                    )
                } else {
                    Modifier
                },
            )
            .clickable(enabled = isOpen, onClick = {
                if (animatePreview) motion.returnToWindow(win, previewBmp, previewBounds, headerPx)
                onSelect()
            })
            .padding(10.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isCompactWidth) 122.dp else 164.dp)
                .onGloballyPositioned { coords ->
                    val bounds = coords.boundsInRoot()
                    val fullyVisible = bounds.width >= coords.size.width * .95f && bounds.height >= coords.size.height * .95f
                    val next = bounds.takeIf { fullyVisible && it.width > 0f && it.height > 0f }
                    if (previewBounds != null && previewBounds != next) motion.cancelEntry(win.windowId)
                    previewBounds = next
                }
                .clip(previewShape)
                .background(OpalPalette.WindowCanvasBg.copy(alpha = 0.78f))
                .border(0.75.dp, OpalPalette.BorderHairline, previewShape),
        ) {
            val bmp = previewBmp
            if (bmp != null && !bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = displayTitle,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = if (motion.hidesPreview(win.windowId)) 0f else 1f },
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    OpalText(
                        text = if (win.isLive) {
                            stringResource(R.string.workspace_expose_live_vd, win.displayId)
                        } else {
                            stringResource(R.string.workspace_expose_tap_wake)
                        },
                        fontSize = 11.5.sp,
                        color = OpalPalette.TextMuted,
                    )
                }
            }
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(badgeBg)
                    .border(0.6.dp, badgeBorder, RoundedCornerShape(999.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(stateDotColor),
                )
                Spacer(Modifier.width(5.dp))
                OpalText(
                    text = stateLabel,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = badgeText,
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(7.dp),
            ) {
                OpalGlyphButton(glyph = ChromeGlyph.CLOSE, size = 24.dp, dangerHover = true, onClick = onClose)
            }
        }
        Spacer(Modifier.height(9.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            val loadedIcon = icon
            if (loadedIcon != null) {
                io.github.lengsukq.opaldesk.ui.DesktopStyledAppIcon(
                    bitmap = loadedIcon,
                    preserveProfileBadge = win.isSecondaryProfile,
                    contentDescription = displayTitle,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .border(0.5.dp, OpalPalette.BorderHairline, RoundedCornerShape(8.dp)),
                )
                Spacer(Modifier.width(9.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                OpalText(
                    text = displayTitle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                OpalText(
                    text = "${win.contentWidth}×${win.contentHeight} · ${win.contentDpi} dpi",
                    fontSize = 10.5.sp,
                    color = OpalPalette.TextSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}
