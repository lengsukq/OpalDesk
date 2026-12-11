package io.github.lengsukq.opaldesk.compositor

import androidx.compose.animation.AnimatedVisibility
import io.github.lengsukq.opaldesk.ui.desktopMotionClick
import io.github.lengsukq.opaldesk.ui.DesktopMotion
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.runtime.key
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import io.github.lengsukq.opaldesk.ui.LocalDockShortcutDrag
import io.github.lengsukq.opaldesk.ui.spotlightDragGesture
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.bar.*
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.DockCustomizationStore
import io.github.lengsukq.opaldesk.prefs.DockGlassStyle
import io.github.lengsukq.opaldesk.prefs.DockPosition
import io.github.lengsukq.opaldesk.protocol.AppProfileKey
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.widgets.DockWidgetType
import io.github.lengsukq.opaldesk.widgets.DockWidgetsStripHost
import io.github.lengsukq.opaldesk.ui.LocalOpalColors
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.UnifiedAppItem
import io.github.lengsukq.opaldesk.ui.UnifiedAppLauncherPanel
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface
import io.github.lengsukq.opaldesk.ui.onTapOrContextAction
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin


private data class TaskbarAppSlot(
    val pkg: String,
    val cls: String,
    val label: String,
    val userId: Int,
    val profileType: String,
) {
    val appKey: String get() = AppProfileKey.format(pkg, userId)
}

/**
 * Centered Floating macOS Liquid Glass Dock (adaptive for both wide tablet/monitor and compact
 * portrait phone screens), preserving Samsung DeX's intuitive Launchpad + Running Apps + Navigation.
 */
@Composable
fun DexMacTaskbar(
    allApps: List<InstalledAppEntry>,
    dockPinnedPkgs: List<String>,
    windows: List<CompositorWindow>,
    showAppDrawer: Boolean = false,
    showExpose: Boolean,
    showSpotlight: Boolean = false,
    showControlCenter: Boolean = false,
    showNotificationCenter: Boolean = false,
    unreadNotificationCount: Int = 0,
    hasOpenOverlay: Boolean = false,
    isCompactWidth: Boolean = false,
    dockOpacity: Float = DockAppearancePolicy.DEFAULT_OPACITY,
    dockScale: Float = DockAppearancePolicy.DEFAULT_SCALE,
    imeActive: Boolean = false,
    onToggleSoftKeyboard: (() -> Unit)? = null,
    onToggleAppDrawer: () -> Unit = {},
    onOpenSearch: () -> Unit,
    onToggleControlCenter: () -> Unit = {},
    onToggleNotificationCenter: () -> Unit = {},
    onToggleExpose: () -> Unit,
    onSendBackToFocused: () -> Unit,
    onShowDesktopToggle: () -> Unit,
    onLaunchOrToggleApp: (String, String, Int) -> Unit,
    onContextApp: (String, CompositorWindow?, Offset) -> Unit,
    onCollapseToOrb: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    dexSettingsRunning: Boolean = false,
    dexSettingsActive: Boolean = false,
    onToggleDexSettings: () -> Unit = {},
    topBarVisible: Boolean = false,
    stageAutoHideOverride: Boolean? = null,
    stageMode: Boolean = false,
    showTiling: Boolean = false,
    onToggleTiling: () -> Unit = {},
    showFileShelf: Boolean = false,
    onToggleFileShelf: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val layouts by BarLayoutStore.observe(ctx).collectAsState()
    val dockDrag = LocalDockShortcutDrag.current
    val desktopDrag = io.github.lengsukq.opaldesk.ui.LocalDesktopShortcutDrag.current
    val desktopDragActive by remember(desktopDrag) { androidx.compose.runtime.derivedStateOf { desktopDrag?.isTransferActive == true } }
    val storedDockCustom by remember(ctx) { DockCustomizationStore.observe(ctx) }.collectAsState()
    val dockCustom = stageAutoHideOverride?.let { storedDockCustom.copy(autoHide = it) } ?: storedDockCustom
    val customLayout = layouts[BarKind.DOCK] ?: BarComponentRegistry.default(BarKind.DOCK)

    val taskbarEntries = remember(dockPinnedPkgs, windows, allApps, dockCustom.showRunningApps) {
        val installedByKey = allApps.associateBy { it.appKey }
        val combined = LinkedHashSet<String>()
        dockPinnedPkgs
            .filter { installedByKey.containsKey(it) }
            .forEach { combined.add(it) }
        if (dockCustom.showRunningApps) {
            windows.forEach { combined.add(it.appKey) }
        }
        combined.map { key ->
            val info = installedByKey[key]
            val win = windows.firstOrNull { it.appKey == key && it.focused && !it.isMinimized } ?: windows.firstOrNull { it.appKey == key }
            val (parsedPkg, parsedUid) = AppProfileKey.parse(key)
            val uid = info?.userId ?: win?.userId ?: parsedUid
            val profileType = info?.profileType?.ifEmpty { win?.profileType.orEmpty() }
                ?: win?.profileType.orEmpty()
            TaskbarAppSlot(
                pkg = info?.pkg ?: win?.pkg ?: parsedPkg,
                cls = info?.activityClass ?: win?.activityClass.orEmpty(),
                label = info?.label ?: win?.title ?: parsedPkg,
                userId = uid,
                profileType = profileType,
            )
        }
    }

    val requestedScale = DockAppearancePolicy.effectiveScale(dockScale, dockCustom.sizePreset)
    // The lazy dock regions already scroll. Never silently shrink the user's
    // selected icon size based on the number of pinned/running apps.
    val clampedScale = requestedScale
    val metrics = remember(clampedScale, isCompactWidth) {
        DockAppearancePolicy.computeMetrics(clampedScale, isCompactWidth)
    }
    val effectiveOpacity = DockAppearancePolicy.effectiveGlassOpacity(dockOpacity, dockCustom.glassStyle)
    val baseEffectScale = DockAppearancePolicy.rimAndEffectScale(effectiveOpacity)
    val rimBoost = DockAppearancePolicy.glassRimBoost(dockCustom.glassStyle)
    val effectScale = (baseEffectScale * rimBoost).coerceIn(0f, 1.35f)
    val isFloating = dockCustom.floatingStyle
    val dockPos = DockCustomizationStore.resolveEffectivePosition(
        position = dockCustom.position,
        orbMode = onCollapseToOrb != null,
        topBarVisible = topBarVisible,
    )
    val isVertical = dockPos.isVertical
    val activeDockWidgets = remember(dockCustom.dockWidgetIds) {
        DockWidgetType.resolveActive(dockCustom.dockWidgetIds)
    }
    val dockShape = if (isFloating) {
        RoundedCornerShape(metrics.cornerRadiusDp.dp)
    } else {
        when (dockPos) {
            DockPosition.BOTTOM -> RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
            DockPosition.TOP -> RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp)
            DockPosition.LEFT -> RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)
            DockPosition.RIGHT -> RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp)
        }
    }
    val tileCorner = ((if (isCompactWidth) 11f else 14f) * clampedScale).coerceIn(8f, 18f).dp
    val iconCorner = ((if (isCompactWidth) 8f else 9f) * clampedScale).coerceIn(6f, 13f).dp
    val hPadDp = metrics.horizontalPaddingDp.dp
    val vPadDp = metrics.verticalPaddingDp.dp
    val leadBtnSize = metrics.leadBtnDp.dp
    val searchBtnSize = metrics.searchBtnDp.dp
    val navBtnSize = metrics.navBtnDp.dp
    val appTileSize = metrics.appTileDp.dp
    val appIconSize = metrics.appIconDp.dp
    var hoveredAppKey by remember { mutableStateOf<String?>(null) }
    val hoveredAppIndex = taskbarEntries.indexOfFirst { it.appKey == hoveredAppKey }
    val onAppHover: (String, Boolean) -> Unit = { key, hovered ->
        if (hovered) hoveredAppKey = key else if (hoveredAppKey == key) hoveredAppKey = null
    }
    val borderWidthDp = when {
        effectScale <= 0.01f -> 0.dp
        dockCustom.glassStyle == DockGlassStyle.FROSTED -> 1.25.dp
        dockCustom.glassStyle == DockGlassStyle.CLEAR -> 0.75.dp
        else -> 1.dp
    }

    var autoHideRevealed by remember { mutableStateOf(false) }
    var isPointerHoveringDock by remember { mutableStateOf(false) }
    var isInteractingWithDock by remember { mutableStateOf(false) }
    var lastDockInteractionToken by remember { mutableLongStateOf(0L) }
    val anyPopoverOpen = hasOpenOverlay || showAppDrawer || showControlCenter || showNotificationCenter || showSpotlight || showExpose
    val autoHideDelayMs = DockAppearancePolicy.autoHideDelayMs(dockCustom.autoHideDelaySec)
    val dockShown = !dockCustom.autoHide || anyPopoverOpen || autoHideRevealed || isPointerHoveringDock || isInteractingWithDock || dockDrag?.item != null || dockDrag?.settling == true || desktopDragActive

    LaunchedEffect(
        dockCustom.autoHide,
        autoHideDelayMs,
        autoHideRevealed,
        isPointerHoveringDock,
        isInteractingWithDock,
        anyPopoverOpen,
        lastDockInteractionToken,
    ) {
        if (!dockCustom.autoHide) {
            autoHideRevealed = false
            isInteractingWithDock = false
            return@LaunchedEffect
        }
        if (DockAppearancePolicy.shouldStartAutoHideCountdown(
                autoHide = dockCustom.autoHide,
                revealed = autoHideRevealed,
                isPointerHovering = isPointerHoveringDock,
                isInteracting = isInteractingWithDock,
                anyPopoverOpen = anyPopoverOpen,
            )
        ) {
            delay(autoHideDelayMs)
            autoHideRevealed = false
        }
    }

    val outerAlignment = when (dockPos) {
        DockPosition.BOTTOM -> Alignment.BottomCenter
        DockPosition.TOP -> Alignment.TopCenter
        DockPosition.LEFT -> Alignment.CenterStart
        DockPosition.RIGHT -> Alignment.CenterEnd
    }
    val edgePad = if (isFloating && dockShown) {
        val sideMargin = if (isCompactWidth) 8.dp else 14.dp
        when (dockPos) {
            DockPosition.BOTTOM -> Modifier.padding(start = sideMargin, end = sideMargin, bottom = metrics.bottomMarginDp.dp)
            DockPosition.TOP -> Modifier.padding(start = sideMargin, end = sideMargin, top = 6.dp)
            // The host already excludes the top bar. Keep both ends of the remaining area balanced.
            DockPosition.LEFT -> Modifier.padding(start = metrics.bottomMarginDp.dp, top = sideMargin, bottom = sideMargin)
            DockPosition.RIGHT -> Modifier.padding(end = metrics.bottomMarginDp.dp, top = sideMargin, bottom = sideMargin)
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .then(if (isVertical) Modifier.fillMaxHeight() else Modifier.fillMaxWidth())
            .then(edgePad),
        contentAlignment = outerAlignment,
    ) {
        if (dockCustom.autoHide && !dockShown) {
            Box(
                modifier = Modifier
                    .then(
                        if (isVertical) Modifier.fillMaxHeight().width(16.dp)
                        else Modifier.fillMaxWidth().height(16.dp),
                    )
                    .pointerInput(Unit) {
                        detectTapGestures { autoHideRevealed = true }
                    }
                    .pointerInput(dockPos) {
                        if (isVertical) {
                            detectHorizontalDragGestures { _, dragAmount ->
                                if ((dockPos == DockPosition.LEFT && dragAmount > 4f) ||
                                    (dockPos == DockPosition.RIGHT && dragAmount < -4f)
                                ) {
                                    autoHideRevealed = true
                                }
                            }
                        } else {
                            detectVerticalDragGestures { _, dragAmount ->
                                if ((dockPos == DockPosition.BOTTOM && dragAmount < -4f) ||
                                    (dockPos == DockPosition.TOP && dragAmount > 4f)
                                ) {
                                    autoHideRevealed = true
                                }
                            }
                        }
                    }
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                if ((ev.type == PointerEventType.Enter || ev.type == PointerEventType.Move) &&
                                    ev.changes.any { it.type == PointerType.Mouse }
                                ) {
                                    autoHideRevealed = true
                                }
                            }
                        }
                    },
                contentAlignment = outerAlignment,
            ) {
                Box(
                    modifier = Modifier
                        .padding(4.dp)
                        .then(if (isVertical) Modifier.width(4.dp).height(64.dp) else Modifier.width(64.dp).height(4.dp))
                        .clip(CircleShape)
                        .background(OpalPalette.TextPrimary.copy(alpha = 0.28f))
                        .border(0.6.dp, Color.White.copy(alpha = 0.32f), CircleShape),
                )
            }
        }

        val enterAnim = when (dockPos) {
            DockPosition.BOTTOM -> fadeIn(tween(170)) + slideInVertically(tween(DesktopMotion.DOCK_ENTER, easing = DesktopMotion.Ease)) { it }
            DockPosition.TOP -> fadeIn(tween(170)) + slideInVertically(tween(DesktopMotion.DOCK_ENTER, easing = DesktopMotion.Ease)) { -it }
            DockPosition.LEFT -> fadeIn(tween(170)) + slideInHorizontally(tween(DesktopMotion.DOCK_ENTER, easing = DesktopMotion.Ease)) { -it }
            DockPosition.RIGHT -> fadeIn(tween(170)) + slideInHorizontally(tween(DesktopMotion.DOCK_ENTER, easing = DesktopMotion.Ease)) { it }
        }
        val exitAnim = when (dockPos) {
            DockPosition.BOTTOM -> fadeOut(tween(150)) + slideOutVertically(tween(DesktopMotion.DOCK_EXIT, easing = DesktopMotion.Ease)) { it }
            DockPosition.TOP -> fadeOut(tween(150)) + slideOutVertically(tween(DesktopMotion.DOCK_EXIT, easing = DesktopMotion.Ease)) { -it }
            DockPosition.LEFT -> fadeOut(tween(150)) + slideOutHorizontally(tween(DesktopMotion.DOCK_EXIT, easing = DesktopMotion.Ease)) { -it }
            DockPosition.RIGHT -> fadeOut(tween(150)) + slideOutHorizontally(tween(DesktopMotion.DOCK_EXIT, easing = DesktopMotion.Ease)) { it }
        }

        AnimatedVisibility(
            visible = dockShown,
            enter = enterAnim,
            exit = exitAnim,
        ) {
            val dockSurfaceModifier = Modifier
                .onGloballyPositioned { coords -> dockDrag?.sourceBounds = coords.boundsInRoot() }
                .pointerInput(dockCustom.autoHide) {
                    if (!dockCustom.autoHide) return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Initial)
                            val anyPressed = ev.changes.any { it.pressed }
                            val hasMouse = ev.changes.any { it.type == PointerType.Mouse }
                            isInteractingWithDock = anyPressed
                            when (ev.type) {
                                PointerEventType.Press,
                                PointerEventType.Move,
                                PointerEventType.Release,
                                PointerEventType.Scroll,
                                -> {
                                    autoHideRevealed = true
                                    lastDockInteractionToken++
                                    if (hasMouse) {
                                        isPointerHoveringDock = true
                                    }
                                }
                                PointerEventType.Enter -> {
                                    if (hasMouse) {
                                        isPointerHoveringDock = true
                                        autoHideRevealed = true
                                        lastDockInteractionToken++
                                    }
                                }
                                PointerEventType.Exit -> {
                                    if (hasMouse) {
                                        isPointerHoveringDock = false
                                        lastDockInteractionToken++
                                    }
                                }
                                else -> {}
                            }
                        }
                    }
                }
                .liquidGlassSurface(
                    shape = dockShape,
                    fill = OpalPalette.dockGlassFill(effectiveOpacity),
                    rim = OpalPalette.dockGlassRim(effectiveOpacity),
                    elevation = ((if (isFloating) 22f else 12f) * baseEffectScale).dp,
                    borderWidth = borderWidthDp,
                    effectAlphaScale = effectScale,
                )
                .pointerInput(onCollapseToOrb != null) {
                    if (onCollapseToOrb != null) {
                        detectTapGestures {}
                    }
                }

            // Optional tools share bounded, lazy regions with app entries; keep recovery outside scrolling.
            val capabilities = DockCapabilities(
                shelf = onToggleFileShelf != null,
                keyboard = onToggleSoftKeyboard != null,
                widgets = activeDockWidgets.isNotEmpty(),
                canCollapse = onCollapseToOrb != null,
                stageMode = stageMode,
            )
            val componentPlan = remember(customLayout, capabilities) {
                DockComponentPolicy.resolve(customLayout, capabilities)
            }
            val explicit = BarComponentRegistry.explicitDockApps(customLayout)
            val pinnedKeys = dockPinnedPkgs.toSet()
            val appKeys = taskbarEntries.map { it.appKey }
            val appIndices = appKeys.withIndex().associate { it.value to it.index }
            val regions = componentPlan.regions.map { ids ->
                ids.flatMap { id ->
                    if (id == BarComponentId.PINNED || BarComponentRegistry.dockAppKey(id) != null) {
                        BarComponentRegistry.dockAppsForItem(id, explicit, pinnedKeys, appKeys).map { key ->
                            DockLayoutEntry(BarComponentRegistry.dockAppId(key), id, metrics.appTileDp, appIndices.getValue(key))
                        }
                    } else listOf(DockLayoutEntry("component:$id", id, when (id) {
                        BarComponentId.WIDGETS -> if (isVertical) (metrics.appTileDp*2.35f+10f).coerceIn(102f,136f)
                            else (metrics.appTileDp*2.75f+12f).coerceIn(124f,156f)
                        BarComponentId.APPS -> metrics.leadBtnDp
                        BarComponentId.SEARCH, BarComponentId.CONTROL -> metrics.searchBtnDp
                        else -> metrics.navBtnDp
                    }))
                }
            }
            val renderTool: @Composable (String) -> Unit = { id ->
                when (id) {
                    BarComponentId.APPS -> GlassDockButton(ChromeGlyph.APPS_GRID, showAppDrawer, leadBtnSize, onClick = onToggleAppDrawer)
                    BarComponentId.SEARCH -> GlassDockButton(ChromeGlyph.SEARCH, showSpotlight, searchBtnSize, onClick = onOpenSearch)
                    BarComponentId.CONTROL -> GlassDockSettingButton(showControlCenter, searchBtnSize, onClick = onToggleControlCenter)
                    BarComponentId.SETTINGS -> GlassDockButton(ChromeGlyph.CONSOLE, dexSettingsActive, navBtnSize, onClick = onToggleDexSettings)
                    BarComponentId.SHELF -> if (onToggleFileShelf != null) GlassDockButton(ChromeGlyph.FILE_SHELF, showFileShelf, navBtnSize, onClick = onToggleFileShelf)
                    BarComponentId.KEYBOARD -> if (onToggleSoftKeyboard != null) GlassDockButton(ChromeGlyph.KEYBOARD, imeActive, navBtnSize, onClick = onToggleSoftKeyboard)
                    BarComponentId.NOTIFICATION -> GlassDockNotificationButton(showNotificationCenter, unreadNotificationCount, navBtnSize, onClick = onToggleNotificationCenter)
                    BarComponentId.TILE -> GlassDockButton(ChromeGlyph.TILE_LEFT, showTiling, navBtnSize, onClick = onToggleTiling)
                    BarComponentId.DESKTOP -> GlassDockButton(ChromeGlyph.HOME_DESKTOP, false, navBtnSize, onClick = onShowDesktopToggle)
                    BarComponentId.EXPOSE -> GlassDockButton(if (stageMode) ChromeGlyph.HOME_DESKTOP else ChromeGlyph.EXPOSE, !stageMode && showExpose, navBtnSize, onClick = onToggleExpose)
                    BarComponentId.COLLAPSE -> if (onCollapseToOrb != null) GlassDockButton(ChromeGlyph.CHEVRON_DOWN, false, navBtnSize, onClick = onCollapseToOrb)
                    BarComponentId.WIDGETS -> DockWidgetsStripHost(activeDockWidgets, isVertical, metrics.appTileDp, metrics.itemSpacingDp, onToggleControlCenter)
                }
            }
            val renderEntry: @Composable (DockLayoutEntry, Modifier) -> Unit = { entry, animation ->
                if (entry.appIndex >= 0) {
                    val slot = taskbarEntries[entry.appIndex]
                    TaskbarAppEntryTile(slot, windows, appTileSize, appIconSize, tileCorner, iconCorner, clampedScale, dockCustom.showRunningDots,
                        entry.appIndex, hoveredAppIndex, dockPos, onAppHover, onLaunchOrToggleApp, onContextApp, modifier = animation)
                } else Box(animation) { renderTool(entry.component) }
            }
            // On very narrow screens a fixed recovery cluster can otherwise
            // consume the entire scrollable viewport at 200%.
            val recoverySize = componentPlan.recovery.sumOf {
                (if (it == BarComponentId.APPS) metrics.leadBtnDp else metrics.navBtnDp).toDouble()
            }.toFloat() + componentPlan.recovery.size * metrics.itemSpacingDp
            val screen = androidx.compose.ui.platform.LocalConfiguration.current
            val availableAxis = if (isVertical) minOf(screen.screenHeightDp.toFloat(), if (isFloating) 560f else Float.MAX_VALUE)
                else minOf(screen.screenWidthDp.toFloat(), if (isFloating) metrics.maxWidthDp else Float.MAX_VALUE)
            val scrollRecovery = recoverySize + metrics.horizontalPaddingDp * 2 + metrics.appTileDp > availableAxis
            val renderedRegions = if (scrollRecovery) regions + listOf(componentPlan.recovery.map { id ->
                DockLayoutEntry("component:$id", id, if (id == BarComponentId.APPS) metrics.leadBtnDp else metrics.navBtnDp)
            }) else regions
            if (isVertical) {
                Column(Modifier.then(if (isFloating) Modifier.heightIn(max = 560.dp) else Modifier.fillMaxHeight())
                    .then(dockSurfaceModifier).padding(horizontal = vPadDp, vertical = hPadDp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(metrics.itemSpacingDp.dp, Alignment.CenterVertically)) {
                    DockLayoutRenderer(renderedRegions, true, metrics.itemSpacingDp.dp, Modifier.weight(1f, fill = false), renderEntry)
                    if (!scrollRecovery) componentPlan.recovery.forEach { renderTool(it) }
                }
            } else {
                Row(Modifier.then(if (isFloating) Modifier.widthIn(max = metrics.maxWidthDp.dp) else Modifier.fillMaxWidth())
                    .then(dockSurfaceModifier).padding(horizontal = hPadDp, vertical = vPadDp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(metrics.itemSpacingDp.dp, Alignment.CenterHorizontally)) {
                    DockLayoutRenderer(renderedRegions, false, metrics.itemSpacingDp.dp, Modifier.weight(1f, fill = false), renderEntry)
                    if (!scrollRecovery) componentPlan.recovery.forEach { renderTool(it) }
                }
            }
        }
    }
}

@Composable
private fun TaskbarAppEntryTile(
    slot: TaskbarAppSlot,
    windows: List<CompositorWindow>,
    appTileSize: Dp,
    appIconSize: Dp,
    tileCorner: Dp,
    iconCorner: Dp,
    clampedScale: Float,
    showRunningDots: Boolean,
    index: Int,
    hoveredIndex: Int,
    dockPosition: DockPosition,
    onAppHover: (String, Boolean) -> Unit,
    onLaunchOrToggleApp: (String, String, Int) -> Unit,
    onContextApp: (String, CompositorWindow?, Offset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val drag = LocalDockShortcutDrag.current
    var icon by remember(slot.appKey) { mutableStateOf<ImageBitmap?>(AppCatalogRepository.getCachedIcon(slot.pkg, slot.userId)) }
    LaunchedEffect(slot.appKey, slot.profileType) { if (icon == null) icon = AppCatalogRepository.loadAppIconAsync(ctx, slot.pkg, slot.userId, slot.profileType) }
    val runningWindows = windows.filter { it.appKey == slot.appKey }
    val runningWin = runningWindows.firstOrNull { it.focused && !it.isMinimized } ?: runningWindows.firstOrNull { !it.isMinimized } ?: runningWindows.firstOrNull()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val latestHoverCallback by rememberUpdatedState(onAppHover)
    LaunchedEffect(hovered, slot.appKey) { latestHoverCallback(slot.appKey, hovered) }
    DisposableEffect(slot.appKey) { onDispose { latestHoverCallback(slot.appKey, false) } }
    val isDragging = drag?.item != null || drag?.settling == true
    val marker = remember(dockPosition, clampedScale) { dockRunningMarker(dockPosition, clampedScale) }
    val indicatorSpace = if (showRunningDots) marker.hoverClearance.value else 0f
    val targetScale = if (isDragging) 1f else DockMotionPolicy.magnification(index, hoveredIndex,
        appTileSize.value - indicatorSpace, appIconSize.value + 2f)
    val hoverScale = animateFloatAsState(targetScale, tween(DesktopMotion.FOCUS, easing = DesktopMotion.Ease), label = "dockIconHover")
    var launchPulse by remember(slot.appKey) { mutableIntStateOf(0) }
    val pulse = remember(slot.appKey) { Animatable(0f) }
    LaunchedEffect(launchPulse) {
        if (launchPulse > 0) {
            pulse.snapTo(0f)
            pulse.animateTo(1f, tween(DesktopMotion.DOCK_LAUNCH_LIFT, easing = DesktopMotion.Ease))
            pulse.animateTo(0f, tween(DesktopMotion.DOCK_LAUNCH_SETTLE, easing = DesktopMotion.Ease))
        } else pulse.snapTo(0f)
    }
    val launch = {
        if (runningWin == null) launchPulse++
        onLaunchOrToggleApp(slot.pkg, slot.cls, slot.userId)
    }
    val isFocused = runningWin != null && runningWin.focused && !runningWin.isMinimized
    val lifted by remember(drag, slot.appKey) { androidx.compose.runtime.derivedStateOf { drag?.item?.appKey == slot.appKey } }
    val sourceAlpha by animateFloatAsState(if (lifted) .25f else 1f, tween(DesktopMotion.EXIT, easing = DesktopMotion.Ease), label = "dockLiftAlpha")
    val host = LocalView.current
    val anchorOwner = remember(slot.appKey) { Any() }
    DisposableEffect(host, slot.appKey, anchorOwner) {
        onDispose { DockMotionAnchors.remove(host, slot.appKey, anchorOwner) }
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(width = appTileSize, height = appTileSize)
            .onGloballyPositioned { DockMotionAnchors.update(host, slot.appKey, anchorOwner, it.boundsInRoot()) }
            .hoverable(interaction)
            .clip(RoundedCornerShape(tileCorner))
            .background(
                when {
                    isFocused -> OpalPalette.ChipActiveFill
                    runningWin != null -> OpalPalette.ChipFill
                    else -> Color.Transparent
                },
            )
            .border(
                width = if (isFocused) 0.85.dp else 0.dp,
                color = if (isFocused) OpalPalette.BorderFocused else Color.Transparent,
                shape = RoundedCornerShape(tileCorner),
            )
            .then(if (drag != null) Modifier.spotlightDragGesture(slot.appKey, slot.label, icon, drag,
                onSecondaryTap = { rootPos -> onContextApp(slot.appKey, runningWin, rootPos) },
                onTap = launch,
            ) else Modifier.onTapOrContextAction(
                slot.appKey, runningWin?.windowId, runningWin?.state, runningWin?.focused,
                onPrimaryTap = launch,
                onContextAction = { rootPos -> onContextApp(slot.appKey, runningWin, rootPos) },
            )),
    ) {
        Box(
            modifier = Modifier.size(appIconSize + 2.dp).graphicsLayer {
                val scale = hoverScale.value
                scaleX = scale; scaleY = scale; alpha = sourceAlpha
                val lift = pulse.value * 3.dp.toPx()
                when (dockPosition) {
                    DockPosition.BOTTOM -> translationY = -lift
                    DockPosition.TOP -> translationY = lift
                    DockPosition.LEFT -> translationX = lift
                    DockPosition.RIGHT -> translationX = -lift
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            val loadedIcon = icon
            if (loadedIcon != null) {
                io.github.lengsukq.opaldesk.ui.DesktopStyledAppIcon(
                    bitmap = loadedIcon,
                    preserveProfileBadge = slot.userId > 0,
                    contentDescription = slot.label,
                    alpha = if (runningWin?.isMinimized == true) 0.56f else 1f,
                    modifier = Modifier
                        .size(appIconSize)
                        .clip(RoundedCornerShape(iconCorner)),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(appIconSize)
                        .clip(RoundedCornerShape(iconCorner))
                        .background(OpalPalette.BgElevated),
                    contentAlignment = Alignment.Center,
                ) {
                    OpalText(
                        text = slot.label.take(1),
                        fontSize = (12f * clampedScale).coerceIn(10f, 16f).sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        if (showRunningDots) {
            val dotScale = animateFloatAsState(if (isFocused) 1f else .5f,
                tween(DesktopMotion.FOCUS, easing = DesktopMotion.Ease), label = "dockRunningDot")
            Box(
                modifier = Modifier.align(marker.edge)
                    .padding(horizontal = if (dockPosition.isVertical) marker.inset else 0.dp,
                        vertical = if (dockPosition.isVertical) 0.dp else marker.inset)
                    .size(marker.width, marker.height)
                    .graphicsLayer {
                        if (dockPosition.isVertical) scaleY = dotScale.value else scaleX = dotScale.value
                    }
                    .clip(CircleShape)
                    .background(
                        when {
                            runningWin == null -> Color.Transparent
                            runningWin.isMinimized -> OpalPalette.TextMuted
                            runningWin.isHibernated -> OpalPalette.AccentAmber
                            isFocused -> OpalPalette.AccentBlue
                            else -> OpalPalette.TextSecondary
                        },
                    ),
            )
        }
    }
}

@Composable
private fun GlassDockButton(
    glyph: ChromeGlyph,
    active: Boolean,
    size: Dp = 38.dp,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape((size * 0.34f).coerceIn(9.dp, 16.dp))
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(if (active) OpalPalette.AccentBlue else OpalPalette.ChipFill)
            .border(
                width = 0.75.dp,
                color = if (active) OpalPalette.AccentBlue else OpalPalette.BorderHairline,
                shape = shape,
            )
            .desktopMotionClick(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        OpalGlyphIcon(
            glyph = glyph,
            tint = if (active) Color.White else OpalPalette.TextPrimary.copy(alpha = 0.86f),
            size = size * 0.46f,
        )
    }
}

@Composable
private fun GlassDockNotificationButton(
    active: Boolean,
    unreadCount: Int,
    size: Dp = 34.dp,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape((size * 0.34f).coerceIn(9.dp, 16.dp))
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(if (active) OpalPalette.AccentBlue else OpalPalette.ChipFill)
            .border(
                width = 0.75.dp,
                color = if (active) OpalPalette.AccentBlue else OpalPalette.BorderHairline,
                shape = shape,
            )
            .desktopMotionClick(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        OpalGlyphIcon(
            glyph = ChromeGlyph.NOTIFICATIONS,
            tint = if (active) Color.White else OpalPalette.TextPrimary.copy(alpha = 0.86f),
            size = size * 0.46f,
        )
        if (unreadCount > 0) {
            val badgeText = if (unreadCount > 9) "9+" else "$unreadCount"
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 2.dp, end = 2.dp)
                    .clip(CircleShape)
                    .background(OpalPalette.AccentDanger)
                    .padding(horizontal = 3.5.dp, vertical = 0.5.dp),
                contentAlignment = Alignment.Center,
            ) {
                OpalText(
                    text = badgeText,
                    fontSize = 7.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun GlassDockSettingButton(
    active: Boolean,
    size: Dp = 38.dp,
    onClick: () -> Unit,
) {
    val colors = LocalOpalColors.current
    val accent = colors.accentBlue
    val shape = RoundedCornerShape((size * 0.34f).coerceIn(9.dp, 16.dp))
    val fill = if (active) {
        Brush.verticalGradient(
            listOf(
                accent.copy(alpha = if (colors.isDark) 0.92f else 0.95f),
                colors.accentCyan.copy(alpha = if (colors.isDark) 0.78f else 0.84f),
            ),
        )
    } else {
        Brush.verticalGradient(
            listOf(
                if (colors.isDark) Color(0x28FFFFFF) else Color(0x8AFFFFFF),
                colors.chipFill,
            ),
        )
    }
    val borderBrush = if (active) {
        Brush.linearGradient(
            listOf(
                Color.White.copy(alpha = 0.88f),
                colors.accentCyan.copy(alpha = 0.85f),
            ),
        )
    } else {
        Brush.linearGradient(
            listOf(
                colors.glassRimTop.copy(alpha = if (colors.isDark) 0.40f else 0.88f),
                colors.borderHairline,
            ),
        )
    }
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(fill)
            .border(width = if (active) 1.1.dp else 0.8.dp, brush = borderBrush, shape = shape)
            .desktopMotionClick(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(size * 0.48f)) {
            val cx = this.size.width * 0.5f
            val cy = this.size.height * 0.5f
            val sw = 1.65.dp.toPx()
            val innerR = this.size.minDimension * 0.17f
            val bodyR = this.size.minDimension * 0.33f
            val toothOut = this.size.minDimension * 0.47f
            val tint = if (active) Color.White else colors.textPrimary.copy(alpha = 0.88f)
            if (active) {
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color.White.copy(alpha = 0.36f), Color.Transparent),
                        center = Offset(cx, cy),
                        radius = this.size.minDimension * 0.65f,
                    ),
                    radius = this.size.minDimension * 0.65f,
                    center = Offset(cx, cy),
                )
            }
            drawCircle(color = tint, radius = innerR, center = Offset(cx, cy), style = Stroke(sw))
            drawCircle(color = tint, radius = bodyR, center = Offset(cx, cy), style = Stroke(sw))
            for (i in 0 until 8) {
                val rad = (i * 45.0) * PI / 180.0
                drawLine(
                    color = tint,
                    start = Offset(cx + (bodyR * cos(rad)).toFloat(), cy + (bodyR * sin(rad)).toFloat()),
                    end = Offset(cx + (toothOut * cos(rad)).toFloat(), cy + (toothOut * sin(rad)).toFloat()),
                    strokeWidth = sw,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

/**
 * Floating Rounded Liquid Glass App Launcher (macOS Launchpad × Samsung DeX Search & Profile Picker).
 * Delegates directly to [UnifiedAppLauncherPanel] so Local DeX and Remote Standalone Floating Window
 * Picker share one identical search, usage-sorting, and grid component.
 */
@Composable
fun DexAppDrawerPopover(
    apps: List<InstalledAppEntry>,
    desktopPkgs: List<String>,
    dockPinnedPkgs: List<String>,
    onLaunch: (InstalledAppEntry) -> Unit,
    onContextApp: (InstalledAppEntry, Offset) -> Unit,
    maxHeight: Dp = 460.dp,
    modifier: Modifier = Modifier,
    stageAddMode: Boolean = false,
    stageDragEnabled: Boolean = false,
    stageNewGroupMode: Boolean = false,
) {
    val launchCounts by AppPrefs.appLaunchCountsFlow.collectAsState()

    val byKey = remember(apps) { apps.associateBy { it.appKey } }
    val unifiedItems = remember(apps, desktopPkgs, dockPinnedPkgs, launchCounts) {
        val desktopSet = desktopPkgs.toHashSet()
        val dockSet = dockPinnedPkgs.toHashSet()
        apps.map { app ->
            UnifiedAppItem(
                pkg = app.pkg,
                activityClass = app.activityClass,
                label = app.label,
                openCount = launchCounts[app.appKey] ?: if (app.userId == 0) (launchCounts[app.pkg] ?: 0) else 0,
                isPinnedDesktop = desktopSet.contains(app.appKey),
                isPinnedDock = dockSet.contains(app.appKey),
                userId = app.userId,
                profileType = app.profileType,
            )
        }
    }

    UnifiedAppLauncherPanel(
        items = unifiedItems,
        searchPlaceholder = stringResource(R.string.taskbar_drawer_search),
        maxWidth = 580.dp,
        maxHeight = maxHeight,
        onSelectApp = { item ->
            val entry = byKey[item.appKey]
                ?: InstalledAppEntry(item.pkg, item.activityClass, item.label, item.userId, item.profileType)
            onLaunch(entry)
        },
        headerContent = if (stageAddMode || stageDragEnabled) ({
            if (stageAddMode) OpalText(stringResource(if (stageNewGroupMode) R.string.stage_new_group_title else R.string.stage_add_app_title), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            OpalText(stringResource(if (stageNewGroupMode) R.string.stage_new_group_hint else if (stageDragEnabled) R.string.stage_catalog_drag_hint else R.string.stage_add_app_hint),
                fontSize = 12.sp, color = OpalPalette.TextSecondary)
        }) else null,
        onContextApp = if (stageAddMode) null else ({ item, rootPos ->
            val entry = byKey[item.appKey]
                ?: InstalledAppEntry(item.pkg, item.activityClass, item.label, item.userId, item.profileType)
            onContextApp(entry, rootPos)
        }),
        modifier = modifier,
    )
}
