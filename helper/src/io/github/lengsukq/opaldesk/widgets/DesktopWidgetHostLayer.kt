package io.github.lengsukq.opaldesk.widgets

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.compositor.InstalledAppEntry
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.LocalOpalColors
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface
import io.github.lengsukq.opaldesk.widgets.renderers.AppGroupLauncherWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.CalendarWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.ClockTimerWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.DesktopHubCarouselWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.MediaPlayerWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.NotificationOtpWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.QuickActionTilesWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.QuickNotesWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.SystemMonitorWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.TodoChecklistWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.WeatherWidgetContent
import io.github.lengsukq.opaldesk.widgets.renderers.WorkstationStatusWidgetContent
import java.util.Locale
import kotlin.math.roundToInt

private data class WidgetGhostPreview(
    val col: Int,
    val row: Int,
    val colSpan: Int,
    val rowSpan: Int,
    val accent: Color,
)

@Composable
fun DesktopWidgetHostLayer(
    instances: List<DesktopWidgetInstance>,
    isEditMode: Boolean,
    mediaSnapshot: WidgetMediaSnapshot,
    workstationSnapshot: WidgetWorkstationSnapshot,
    notifications: List<WidgetNotificationItem>,
    appShortcuts: List<WidgetAppShortcut>,
    callbacks: DesktopWidgetCallbacks,
    desktopShortcuts: List<DesktopGridShortcutItem> = emptyList(),
    onOpenDexSettings: () -> Unit = {},
    onOpenGuide: () -> Unit = {},
    onContextGuide: (Offset) -> Unit = {},
    onLaunchDesktopApp: (InstalledAppEntry) -> Unit = {},
    onContextDesktopApp: (String, Offset) -> Unit = { _, _ -> },
    onRemoveDesktopShortcut: (DesktopGridShortcutItem) -> Unit = {},
    onEnterEditMode: () -> Unit,
    onExitEditMode: () -> Unit,
    onOpenWidgetStore: () -> Unit,
    onMoveWidget: (id: String, col: Int, row: Int) -> Unit,
    onResizeWidget: (id: String, colSpan: Int, rowSpan: Int) -> Unit,
    onRemoveWidget: (id: String) -> Unit,
    onResetDefaults: () -> Unit,
    modifier: Modifier = Modifier,
    onDropGridChanged: ((DesktopDropGrid) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val isZh = remember(ctx) {
        val lang = runCatching {
            ctx.resources.configuration.locales.takeIf { !it.isEmpty }?.get(0)?.language
        }.getOrNull() ?: Locale.getDefault().language
        lang.equals("zh", ignoreCase = true)
    }
    val desktopDrag = io.github.lengsukq.opaldesk.ui.LocalDesktopShortcutDrag.current
    val externalDragging by remember(desktopDrag) { androidx.compose.runtime.derivedStateOf { desktopDrag?.item != null } }
    var activeGhost by remember(isEditMode) { mutableStateOf<WidgetGhostPreview?>(null) }
    var editingConfigId by remember(isEditMode) { mutableStateOf<String?>(null) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isPortraitCompact = DesktopWidgetGridMath.useAdaptiveGrid(maxWidth.value, maxHeight.value)
        val gridCols = if (isPortraitCompact) {
            if (maxWidth >= 600.dp) 6 else DesktopWidgetGridMath.PORTRAIT_GRID_COLS
        } else {
            DesktopWidgetGridMath.DEFAULT_GRID_COLS
        }
        val slotId by DesktopWidgetStore.activeSlotIdFlow.collectAsState()
        val preferred by remember(ctx,slotId,gridCols) { DesktopPlacementStore.observe(ctx,slotId,gridCols) }.collectAsState()
        val displayInstances = remember(instances, isPortraitCompact, gridCols, preferred) {
            if (isPortraitCompact) {
                DesktopWidgetGridMath.computePortraitLayout(
                    instances = instances,
                    portraitCols = gridCols,
                    portraitRows = DesktopWidgetGridMath.PORTRAIT_DEFAULT_GRID_ROWS,
                    preferred = preferred,
                )
            } else {
                instances
            }
        }
        val baseGridRows = if (isPortraitCompact) {
            DesktopWidgetGridMath.PORTRAIT_DEFAULT_GRID_ROWS
        } else {
            DesktopWidgetGridMath.DEFAULT_GRID_ROWS
        }
        val shortcutSlots = remember(desktopShortcuts, displayInstances, gridCols, baseGridRows, isPortraitCompact, preferred) {
            DesktopPlacementMath.shortcutSlots(desktopShortcuts.map { it.stableKey }, displayInstances, preferred, gridCols, baseGridRows, isPortraitCompact)
        }
        val contentRows = remember(displayInstances, shortcutSlots, baseGridRows, isPortraitCompact) {
            val maxWidgetRow = displayInstances.maxOfOrNull { it.row + it.rowSpan } ?: 0
            val maxShortcutRow = shortcutSlots.maxOfOrNull { it.second + 1 } ?: 0
            if (isPortraitCompact) {
                maxOf(DesktopWidgetGridMath.PORTRAIT_MIN_GRID_ROWS, maxWidgetRow, maxShortcutRow)
            } else {
                maxOf(baseGridRows, maxWidgetRow, maxShortcutRow)
            }
        }

        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val heightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val topClearanceDp = if (isEditMode) 56.dp else if (isPortraitCompact) 6.dp else 0.dp
        val topClearancePx = with(density) { topClearanceDp.toPx() }
        val availableGridHeightPx = (heightPx - topClearancePx).coerceAtLeast(1f)
        val cellW = widthPx / gridCols.toFloat()
        val cellH = if (isPortraitCompact) {
            val minCellH = with(density) { 84.dp.toPx() }
            val maxCellH = with(density) { 104.dp.toPx() }
            (cellW * 1.04f).coerceIn(minCellH, maxCellH)
        } else {
            availableGridHeightPx / DesktopWidgetGridMath.DEFAULT_GRID_ROWS.toFloat()
        }
        val hasLandscapeOverflow = !isPortraitCompact && contentRows > baseGridRows
        val enableVerticalScroll = isPortraitCompact || hasLandscapeOverflow
        val cardGapPx = with(density) { 10.dp.toPx() }
        val bottomScrollPadPx = if (enableVerticalScroll) with(density) { 16.dp.toPx() } else 0f
        val totalGridHeightDp = with(density) { (contentRows * cellH + bottomScrollPadPx).toDp() }
        val scrollState = rememberScrollState()

        val gridContainerModifier = if (enableVerticalScroll) {
            Modifier
                .fillMaxSize()
                .padding(top = topClearanceDp)
                .verticalScroll(scrollState, enabled = activeGhost == null && !externalDragging)
        } else {
            Modifier
                .fillMaxSize()
                .padding(top = topClearanceDp)
        }

        var viewportBounds by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
        var gridOrigin by remember { mutableStateOf(Offset.Zero) }
        val latestGridCallback by rememberUpdatedState(onDropGridChanged)
        androidx.compose.runtime.LaunchedEffect(viewportBounds, gridOrigin, cellW, cellH, gridCols, slotId) {
            if (viewportBounds.width > 0 && viewportBounds.height > 0) latestGridCallback?.invoke(DesktopDropGrid(viewportBounds, gridOrigin, cellW, cellH, gridCols, slotId))
        }
        Box(modifier = gridContainerModifier.onGloballyPositioned { viewportBounds = it.boundsInRoot() }) {
            Box(
                modifier = (if (enableVerticalScroll) {
                    Modifier
                        .fillMaxWidth()
                        .height(totalGridHeightDp)
                } else {
                    Modifier.fillMaxSize()
                }).onGloballyPositioned { coords ->
                    gridOrigin = coords.positionInRoot()
                },
            ) {
                if (isEditMode) {
                    WidgetGridAlignmentDots(
                        gridCols = gridCols,
                        gridRows = contentRows,
                        cellW = cellW,
                        cellH = cellH,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                run {
                    activeGhost?.let { ghost ->
                        val gx = (ghost.col * cellW + cardGapPx * 0.5f).roundToInt()
                        val gy = (ghost.row * cellH + cardGapPx * 0.5f).roundToInt()
                        val gw = (ghost.colSpan * cellW - cardGapPx).coerceAtLeast(48f)
                        val gh = (ghost.rowSpan * cellH - cardGapPx).coerceAtLeast(48f)
                        val ghostShape = RoundedCornerShape(24.dp)
                        Box(
                            modifier = Modifier
                                .offset { IntOffset(gx, gy) }
                                .size(
                                    width = with(density) { gw.toDp() },
                                    height = with(density) { gh.toDp() },
                                )
                                .zIndex(1f)
                                .clip(ghostShape)
                                .background(ghost.accent.copy(alpha = 0.16f))
                                .border(2.dp, ghost.accent.copy(alpha = 0.78f), ghostShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(ghost.accent.copy(alpha = 0.24f))
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                OpalText(
                                    text = "${ghost.colSpan}×${ghost.rowSpan}",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                )
                            }
                        }
                    }
                }

                // Unified Desktop App Shortcuts (1x1 grid cells with zero widget overlap)
                desktopShortcuts.forEachIndexed { idx, shortcutItem ->
                    val slot = shortcutSlots.getOrNull(idx) ?: return@forEachIndexed
                    key(shortcutItem.stableKey) {
                        val sx = (slot.first * cellW).roundToInt()
                        val sy = (slot.second * cellH).roundToInt()
                        var dx by remember(slot, isEditMode) { mutableFloatStateOf(0f) }
                        var dy by remember(slot, isEditMode) { mutableFloatStateOf(0f) }
                        var dragging by remember(isEditMode) { mutableStateOf(false) }
                        val shortcutAccent = OpalPalette.AccentBlue
                        val scale by animateFloatAsState(if (dragging) 1.10f else 1f, tween(130), label = "shortcutDrag")
                        val fallbackDrag = if (isEditMode && desktopDrag == null) {
                            Modifier.pointerInput(shortcutItem.stableKey, slot, cellW, cellH) {
                                detectDragGestures(
                                    onDragStart = { dragging = true; activeGhost = WidgetGhostPreview(slot.first, slot.second, 1, 1, shortcutAccent) },
                                    onDragCancel = { dragging = false; dx = 0f; dy = 0f; activeGhost = null },
                                    onDragEnd = {
                                        val (c, r) = DesktopWidgetGridMath.snapToGrid(sx + dx, sy + dy, cellW, cellH, 1, 1, gridCols, maxOf(contentRows, baseGridRows))
                                        DesktopPlacementStore.place(ctx, slotId, gridCols, shortcutItem.stableKey, c, r)
                                        dragging = false; dx = 0f; dy = 0f; activeGhost = null
                                    },
                                    onDrag = { change, amount ->
                                        change.consume(); dx += amount.x; dy += amount.y
                                        val (c, r) = DesktopWidgetGridMath.snapToGrid(sx + dx, sy + dy, cellW, cellH, 1, 1, gridCols, maxOf(contentRows, baseGridRows))
                                        activeGhost = WidgetGhostPreview(c, r, 1, 1, shortcutAccent)
                                    },
                                )
                            }
                        } else {
                            null
                        }
                        Box(Modifier.offset { IntOffset(sx + dx.roundToInt(), sy + dy.roundToInt()) }
                            .size(with(density) { cellW.toDp() }, with(density) { cellH.toDp() }).zIndex(if (dragging) 40f else 6f)
                            .graphicsLayer { scaleX = scale; scaleY = scale }) {
                            DesktopGridShortcutTile(
                                item = shortcutItem,
                                isEditMode = isEditMode,
                                onOpenDexSettings = onOpenDexSettings,
                                onOpenGuide = onOpenGuide,
                                onContextGuide = onContextGuide,
                                onLaunchApp = onLaunchDesktopApp,
                                onContextApp = onContextDesktopApp,
                                onRemoveShortcut = onRemoveDesktopShortcut,
                                fallbackDragModifier = fallbackDrag,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }

                for (instance in displayInstances) {
                    key(instance.id) {
                        DesktopWidgetCardSlot(
                            instance = instance,
                            isEditMode = isEditMode,
                            adaptiveLayout = isPortraitCompact,
                            isZh = isZh,
                            cellW = cellW,
                            cellH = cellH,
                            cardGapPx = cardGapPx,
                            gridCols = gridCols,
                            gridRows = maxOf(baseGridRows, contentRows),
                            mediaSnapshot = mediaSnapshot,
                            workstationSnapshot = workstationSnapshot,
                            notifications = notifications,
                            appShortcuts = appShortcuts,
                            callbacks = callbacks,
                            onEnterEditMode = onEnterEditMode,
                            onGhostChanged = { activeGhost = it },
                            onMoveCommitted = { col, row ->
                                activeGhost = null
                                if (isPortraitCompact) DesktopPlacementStore.place(ctx,slotId,gridCols,"widget_${instance.id}",col,row)
                                else onMoveWidget(instance.id, col, row)
                            },
                            onResizeCommitted = { cSpan, rSpan ->
                                activeGhost = null
                                if (isPortraitCompact) DesktopWidgetStore.resizeAdaptiveWidget(ctx, instance.id, cSpan, rSpan, gridCols)
                                else onResizeWidget(instance.id, cSpan, rSpan)
                            },
                            onRemove = { onRemoveWidget(instance.id) },
                            onEditConfig = { editingConfigId = instance.id },
                        )
                    }
                }
            }
        }

        if (isEditMode && !externalDragging) {
            WidgetEditActionPill(
                isZh = isZh,
                onOpenWidgetStore = onOpenWidgetStore,
                onResetDefaults = { DesktopPlacementStore.reset(ctx,slotId); onResetDefaults() },
                onDone = onExitEditMode,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 6.dp)
                    .zIndex(50f),
            )
        }
        instances.firstOrNull { it.id == editingConfigId }?.let { target ->
            WidgetConfigEditor(target, appShortcuts, isZh, onSave = { callbacks.onUpdateWidgetConfig(target.id, it) },
                onDismiss = { editingConfigId = null }, modifier = Modifier.zIndex(100f))
        }
    }
}

@Composable
private fun DesktopWidgetCardSlot(
    instance: DesktopWidgetInstance,
    isEditMode: Boolean,
    adaptiveLayout: Boolean,
    isZh: Boolean,
    cellW: Float,
    cellH: Float,
    cardGapPx: Float,
    gridCols: Int,
    gridRows: Int,
    mediaSnapshot: WidgetMediaSnapshot,
    workstationSnapshot: WidgetWorkstationSnapshot,
    notifications: List<WidgetNotificationItem>,
    appShortcuts: List<WidgetAppShortcut>,
    callbacks: DesktopWidgetCallbacks,
    onEnterEditMode: () -> Unit,
    onGhostChanged: (WidgetGhostPreview?) -> Unit,
    onMoveCommitted: (Int, Int) -> Unit,
    onResizeCommitted: (Int, Int) -> Unit,
    onRemove: () -> Unit,
    onEditConfig: () -> Unit,
) {
    val density = LocalDensity.current
    val colors = LocalOpalColors.current
    val spec = DesktopWidgetCatalog.specOf(instance.type)
    val accent = Color(spec.accentColorHex)

    var dragDx by remember(instance.id, instance.col, instance.row, isEditMode) { mutableFloatStateOf(0f) }
    var dragDy by remember(instance.id, instance.col, instance.row, isEditMode) { mutableFloatStateOf(0f) }
    var resizeDw by remember(instance.id, instance.colSpan, instance.rowSpan, isEditMode) { mutableFloatStateOf(0f) }
    var resizeDh by remember(instance.id, instance.colSpan, instance.rowSpan, isEditMode) { mutableFloatStateOf(0f) }
    var isDragging by remember(instance.id, isEditMode) { mutableStateOf(false) }

    val baseX = instance.col * cellW + cardGapPx * 0.5f
    val baseY = instance.row * cellH + cardGapPx * 0.5f
    val baseW = (instance.colSpan * cellW - cardGapPx).coerceAtLeast(96f)
    val baseH = (instance.rowSpan * cellH - cardGapPx).coerceAtLeast(80f)

    val renderX = (baseX + dragDx).roundToInt()
    val renderY = (baseY + dragDy).roundToInt()
    val renderW = (baseW + resizeDw).coerceAtLeast(96f)
    val renderH = (baseH + resizeDh).coerceAtLeast(80f)
    val liftScale by animateFloatAsState(if (isDragging) 1.025f else 1f, tween(140), label = "widgetLift")

    val widthDp = with(density) { renderW.toDp() }
    val heightDp = with(density) { renderH.toDp() }
    val contentPadding = if (widthDp < 200.dp || heightDp < 140.dp) 7.dp else 12.dp
    val options = remember(instance.configJson) { instance.options() }
    val sizeClass = if (options.optBoolean("compactStyle", false)) WidgetSizeClass.COMPACT else DesktopWidgetGridMath.computePhysicalSizeClass(
        (widthDp - contentPadding * 2).value, (heightDp - contentPadding * 2).value,
    )
    val cardShape = RoundedCornerShape(24.dp)
    val glassFill = Brush.verticalGradient(
        listOf(
            (if (colors.isDark) Color(0xFF242D42) else Color(0xFFFFFFFF)).copy(alpha = when(options.optInt("cardOpacity",1)) { 0 -> .35f; 2 -> .98f; else -> if (colors.isDark) .48f else .64f }),
            (if (colors.isDark) Color(0xFF131826) else Color(0xFFEAF1FC)).copy(alpha = when(options.optInt("cardOpacity",1)) { 0 -> .32f; 2 -> .98f; else -> .45f }),
        ),
    )
    val editRim = Brush.linearGradient(
        listOf(
            accent.copy(alpha = 0.92f),
            OpalPalette.AccentCyan.copy(alpha = 0.85f),
            accent.copy(alpha = 0.72f),
        ),
    )

    Box(
        modifier = Modifier
            .offset { IntOffset(renderX, renderY) }
            .size(
                width = with(density) { renderW.toDp() },
                height = with(density) { renderH.toDp() },
            )
            .zIndex(if (isDragging) 30f else 10f)
            .graphicsLayer { scaleX = liftScale; scaleY = liftScale },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .liquidGlassSurface(
                    shape = cardShape,
                    fill = glassFill,
                    rim = if (isEditMode) editRim else OpalPalette.LiquidGlassRim,
                    elevation = if (isDragging) 26.dp else 18.dp,
                    borderWidth = if (isEditMode) 1.6.dp else 1.dp,
                )
                .then(
                    if (!isEditMode) {
                        Modifier.pointerInput(instance.id) {
                            detectTapGestures(onLongPress = { onEnterEditMode() })
                        }
                    } else {
                        Modifier
                    },
                )
                .padding(contentPadding),
        ) {
            when (instance.type) {
                DesktopWidgetType.DESKTOP_HUB -> DesktopHubCarouselWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    media = mediaSnapshot,
                    status = workstationSnapshot,
                    notifications = notifications,
                    callbacks = callbacks,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.MEDIA_PLAYER -> MediaPlayerWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    media = mediaSnapshot,
                    callbacks = callbacks,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.CLOCK_TIMER -> ClockTimerWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.WORKSTATION_STATUS -> WorkstationStatusWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    status = workstationSnapshot,
                    callbacks = callbacks,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.NOTIFICATION_OTP -> NotificationOtpWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    notifications = notifications,
                    callbacks = callbacks,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.QUICK_NOTES -> QuickNotesWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    callbacks = callbacks,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.APP_GROUP_LAUNCHER -> AppGroupLauncherWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    apps = appShortcuts,
                    callbacks = callbacks,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.TODO_CHECKLIST -> TodoChecklistWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    callbacks = callbacks,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.WEATHER_FORECAST -> WeatherWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    callbacks = callbacks,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.SYSTEM_MONITOR -> SystemMonitorWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.CALENDAR_MONTH -> CalendarWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
                DesktopWidgetType.QUICK_ACTION_TILES -> QuickActionTilesWidgetContent(
                    instance = instance,
                    sizeClass = sizeClass,
                    workstation = workstationSnapshot,
                    apps = appShortcuts,
                    callbacks = callbacks,
                    isZh = isZh,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        if (isEditMode) {
            Box(Modifier.fillMaxSize().pointerInput(instance.id, instance.col, instance.row, instance.colSpan, instance.rowSpan, cellW, cellH) {
                detectDragGestures(onDragStart = { isDragging = true; onGhostChanged(WidgetGhostPreview(instance.col, instance.row, instance.colSpan, instance.rowSpan, accent)) },
                    onDragCancel = { isDragging = false; dragDx = 0f; dragDy = 0f; onGhostChanged(null) },
                    onDragEnd = {
                        val (c,r) = DesktopWidgetGridMath.snapToGrid(instance.col*cellW+dragDx,instance.row*cellH+dragDy,cellW,cellH,instance.colSpan,instance.rowSpan,gridCols,gridRows)
                        isDragging = false; dragDx = 0f; dragDy = 0f; onMoveCommitted(c,r)
                    }, onDrag = { change, amount ->
                        change.consume(); dragDx += amount.x; dragDy += amount.y
                        val (c,r) = DesktopWidgetGridMath.snapToGrid(instance.col*cellW+dragDx,instance.row*cellH+dragDy,cellW,cellH,instance.colSpan,instance.rowSpan,gridCols,gridRows)
                        onGhostChanged(WidgetGhostPreview(c,r,instance.colSpan,instance.rowSpan,accent))
                    })
            })
            Box(Modifier.align(Alignment.TopStart).offset(x = (-4).dp, y = (-6).dp).size(28.dp)
                .clip(CircleShape).background(OpalPalette.GlassPopover.copy(alpha = 1f))
                .border(1.dp, accent.copy(alpha = .6f), CircleShape).clickable(onClick = onEditConfig), contentAlignment = Alignment.Center) {
                OpalGlyphIcon(ChromeGlyph.CONTROL_CENTER, tint = accent, size = 14.dp)
            }
            // Top-right frosted delete button
            FrostedDeleteBadge(
                onClick = onRemove,
                badgeSize = 26.dp,
                iconSize = 11.dp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 6.dp, y = (-6).dp),
            )

            // Adaptive grids reflow on commit; desktop retains direct free positioning.
            run {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = (-2).dp, y = (-2).dp)
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(if (colors.isDark) Color(0xE0232A3C) else Color(0xF2FFFFFF))
                        .border(1.2.dp, accent.copy(alpha = 0.78f), CircleShape)
                        .pointerInput(instance.id, instance.col, instance.row, instance.colSpan, instance.rowSpan, cellW, cellH) {
                            detectDragGestures(
                                onDragStart = {
                                    isDragging = true
                                    onGhostChanged(
                                        WidgetGhostPreview(instance.col, instance.row, instance.colSpan, instance.rowSpan, accent),
                                    )
                                },
                                onDragCancel = {
                                    isDragging = false
                                    resizeDw = 0f
                                    resizeDh = 0f
                                    onGhostChanged(null)
                                },
                                onDragEnd = {
                                    val rawColSpan = ((instance.colSpan * cellW + resizeDw) / cellW).roundToInt()
                                    val rawRowSpan = ((instance.rowSpan * cellH + resizeDh) / cellH).roundToInt()
                                    val clamped = if (adaptiveLayout) {
                                        val cols = rawColSpan.coerceIn(minOf(2, gridCols), gridCols)
                                        val rows = rawRowSpan.coerceIn(spec.minRowSpan, spec.maxRowSpan)
                                        instance.copy(col = instance.col.coerceAtMost(gridCols - cols), colSpan = cols, rowSpan = rows)
                                    } else DesktopWidgetGridMath.clampInstance(
                                        instance.copy(colSpan = rawColSpan, rowSpan = rawRowSpan),
                                        gridCols = gridCols,
                                        gridRows = maxOf(gridRows, instance.row + rawRowSpan.coerceIn(spec.minRowSpan, spec.maxRowSpan)),
                                    )
                                    isDragging = false
                                    resizeDw = 0f
                                    resizeDh = 0f
                                    onResizeCommitted(clamped.colSpan, clamped.rowSpan)
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    resizeDw += dragAmount.x
                                    resizeDh += dragAmount.y
                                    val rawColSpan = ((instance.colSpan * cellW + resizeDw) / cellW).roundToInt()
                                    val rawRowSpan = ((instance.rowSpan * cellH + resizeDh) / cellH).roundToInt()
                                    val clamped = if (adaptiveLayout) {
                                        val cols = rawColSpan.coerceIn(minOf(2, gridCols), gridCols)
                                        val rows = rawRowSpan.coerceIn(spec.minRowSpan, spec.maxRowSpan)
                                        instance.copy(col = instance.col.coerceAtMost(gridCols - cols), colSpan = cols, rowSpan = rows)
                                    } else DesktopWidgetGridMath.clampInstance(
                                        instance.copy(colSpan = rawColSpan, rowSpan = rawRowSpan),
                                        gridCols = gridCols,
                                        gridRows = maxOf(gridRows, instance.row + rawRowSpan.coerceIn(spec.minRowSpan, spec.maxRowSpan)),
                                    )
                                    onGhostChanged(
                                        WidgetGhostPreview(clamped.col, clamped.row, clamped.colSpan, clamped.rowSpan, accent),
                                    )
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.size(12.dp)) {
                        val sw = 1.6.dp.toPx()
                        drawLine(accent, Offset(size.width * 0.25f, size.height * 0.85f), Offset(size.width * 0.85f, size.height * 0.25f), sw, StrokeCap.Round)
                        drawLine(accent, Offset(size.width * 0.58f, size.height * 0.85f), Offset(size.width * 0.85f, size.height * 0.58f), sw, StrokeCap.Round)
                    }
                }
            }
        }
    }
}

@Composable
private fun WidgetGridAlignmentDots(
    gridCols: Int,
    gridRows: Int,
    cellW: Float,
    cellH: Float,
    modifier: Modifier = Modifier,
) {
    val dotColor = if (OpalPalette.isDark) Color.White.copy(alpha = 0.22f) else Color(0xFF0F172A).copy(alpha = 0.16f)
    Canvas(modifier = modifier) {
        val r = 2.dp.toPx()
        for (row in 0..gridRows) {
            val y = row * cellH
            for (col in 0..gridCols) {
                val x = col * cellW
                drawCircle(color = dotColor, radius = r, center = Offset(x, y))
            }
        }
    }
}

@Composable
private fun WidgetEditActionPill(
    isZh: Boolean,
    onOpenWidgetStore: () -> Unit,
    onResetDefaults: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .liquidGlassSurface(
                shape = CircleShape,
                fill = OpalPalette.LiquidPopoverFill,
                rim = OpalPalette.LiquidGlassRim,
                elevation = 22.dp,
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OpalButton(
            label = if (isZh) "+ 组件商店" else "+ Widget Store",
            onClick = onOpenWidgetStore,
            accent = OpalPalette.AccentCyan,
            filled = false,
            compact = true,
        )
        OpalButton(
            label = if (isZh) "清空组件" else "Clear All",
            onClick = onResetDefaults,
            accent = OpalPalette.AccentAmber,
            filled = false,
            compact = true,
        )
        OpalButton(
            label = if (isZh) "完成编辑" else "Done",
            onClick = onDone,
            accent = OpalPalette.AccentBlue,
            filled = true,
            compact = true,
        )
    }
}
