package io.github.lengsukq.opaldesk.compositor

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.external.ExternalDisplayPolicy
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.DockCustomizationConfig
import io.github.lengsukq.opaldesk.prefs.DockCustomizationStore
import io.github.lengsukq.opaldesk.prefs.DockGlassStyle
import io.github.lengsukq.opaldesk.prefs.DockPosition
import io.github.lengsukq.opaldesk.prefs.DockSizePreset
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalSegmentedRow
import io.github.lengsukq.opaldesk.ui.OpalStatusBadge
import io.github.lengsukq.opaldesk.ui.OpalSwitchRow
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.QuickSlotSwitcherStrip
import io.github.lengsukq.opaldesk.ui.WiredDisplayRotationOptions
import kotlin.math.abs

/**
 * Tab 1 (`Windows`) of the 4-Tab Workstation Control Center:
 * Profile Slots 1..5, 10 Window Tiling presets, Expose/Minimize/Close All, and DPI/IME/Shortcuts.
 */
@Composable
internal fun ControlCenterWindowsTab(
    totalWindows: Int,
    canvasW: Int,
    canvasH: Int,
    showMoreTiling: Boolean,
    onToggleMoreTiling: () -> Unit,
    onApplyTilingLayout: (WindowTilingLayout) -> Unit,
    onOpenExpose: () -> Unit,
    onMinimizeAll: () -> Unit,
    onCloseAll: () -> Unit,
    onOpenDpiSettings: () -> Unit,
    onOpenImeSettings: () -> Unit,
    onOpenKeyboardShortcuts: () -> Unit,
) {
    QuickSlotSwitcherStrip(
        compact = true,
        showRestoreButton = true,
        canvasW = canvasW,
        canvasH = canvasH,
    )

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(
                text = stringResource(R.string.taskbar_cc_tiling_label),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextSecondary,
            )
            OpalText(
                text = stringResource(if (showMoreTiling) R.string.common_collapse else R.string.taskbar_cc_more_tiling),
                fontSize = 11.sp,
                color = OpalPalette.AccentBlue,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(OpalPalette.ChipActiveFill)
                    .clickable(onClick = onToggleMoreTiling)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        val primaryTiles = listOf(
            WindowTilingLayout.SPLIT_2_COLS,
            WindowTilingLayout.SPLIT_2_MAIN_SIDE,
            WindowTilingLayout.SPLIT_3_COLS,
            WindowTilingLayout.SPLIT_4_GRID,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            primaryTiles.forEach { layout ->
                TilingPresetTile(
                    layout = layout,
                    enabled = totalWindows > 0,
                    onClick = { onApplyTilingLayout(layout) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (showMoreTiling) {
            val extraTiles = listOf(
                WindowTilingLayout.SPLIT_3_MAIN_STACK,
                WindowTilingLayout.SPLIT_4_COLS,
                WindowTilingLayout.SPLIT_5_COLS,
                WindowTilingLayout.SPLIT_6_GRID,
                WindowTilingLayout.SPLIT_8_GRID,
                WindowTilingLayout.CASCADE,
            )
            extraTiles.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { layout ->
                        TilingPresetTile(
                            layout = layout,
                            enabled = totalWindows > 0,
                            onClick = { onApplyTilingLayout(layout) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(3 - row.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OpalButton(
            label = stringResource(R.string.taskbar_recents),
            compact = true,
            filled = false,
            accent = OpalPalette.AccentCyan,
            onClick = onOpenExpose,
            modifier = Modifier.weight(1f),
        )
        OpalButton(
            label = stringResource(R.string.taskbar_cc_minimize_all),
            compact = true,
            filled = false,
            enabled = totalWindows > 0,
            accent = OpalPalette.AccentBlue,
            onClick = onMinimizeAll,
            modifier = Modifier.weight(1f),
        )
        OpalButton(
            label = stringResource(R.string.dash_hero_close_all_windows),
            compact = true,
            filled = false,
            enabled = totalWindows > 0,
            accent = OpalPalette.AccentAmber,
            onClick = onCloseAll,
            modifier = Modifier.weight(1f),
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OpalButton(
            label = stringResource(R.string.taskbar_cc_window_dpi),
            compact = true,
            filled = false,
            accent = OpalPalette.AccentBlue,
            onClick = onOpenDpiSettings,
            modifier = Modifier.weight(1f),
        )
        OpalButton(
            label = stringResource(R.string.taskbar_cc_ime),
            compact = true,
            filled = false,
            accent = OpalPalette.AccentEmerald,
            onClick = onOpenImeSettings,
            modifier = Modifier.weight(1f),
        )
        OpalButton(
            label = stringResource(R.string.taskbar_cc_shortcuts),
            compact = true,
            filled = false,
            accent = OpalPalette.AccentCyan,
            onClick = onOpenKeyboardShortcuts,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Tab 2 (`Display`) of the 4-Tab Workstation Control Center:
 * Resolution & Refresh Rate, Window Rendering Clarity, External UI Scale, Mouse Target, Auto-Blackout, and Wired Rotation.
 */
@Composable
internal fun ControlCenterDisplayTab(
    canvasW: Int,
    canvasH: Int,
    targetFps: Int,
    actualRefreshHz: Int,
    maxSupportedRefreshHz: Int,
    windowSupersampleMode: Int,
    isRemoteCast: Boolean,
    externalUiScale: Float,
    mouseTargetMode: Int,
    isExternalMonitor: Boolean,
    hostScreenOff: Boolean,
    autoBlackoutOnCast: Boolean,
    showHostScreenToggle: Boolean,
    infoCardShape: RoundedCornerShape,
    onSelectTargetFps: (Int) -> Unit,
    onSelectWindowSupersample: (Int) -> Unit,
    onOpenResolutionSettings: (() -> Unit)?,
    onToggleAutoBlackout: (Boolean) -> Unit,
    onSelectUiScale: (Float) -> Unit,
    onSelectMouseTarget: (Int) -> Unit,
) {
    val effActualHz = actualRefreshHz.coerceAtLeast(24)
    val effMaxHz = maxSupportedRefreshHz.coerceAtLeast(effActualHz)
    val fpsReached = targetFps <= 0 || abs(effActualHz - targetFps) <= 2
    val refreshStatusHint = ExternalDisplayPolicy.formatRefreshStatusHint(
        targetFps = targetFps,
        actualRefreshHz = effActualHz,
        maxSupportedHz = effMaxHz,
        isRemoteCast = isRemoteCast,
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(infoCardShape)
            .background(OpalPalette.ChipFill)
            .border(0.75.dp, OpalPalette.BorderHairline, infoCardShape)
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(
                text = stringResource(R.string.taskbar_cc_res_fps),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextPrimary,
            )
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(
                        if (fpsReached) OpalPalette.AccentEmerald.copy(alpha = 0.18f)
                        else OpalPalette.AccentAmber.copy(alpha = 0.18f),
                    )
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                OpalText(
                    text = "${canvasW}×${canvasH} · ${effActualHz}Hz",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (fpsReached) OpalPalette.AccentEmerald else OpalPalette.AccentAmber,
                    maxLines = 1,
                )
            }
        }

        OpalText(
            text = refreshStatusHint,
            fontSize = 10.sp,
            color = OpalPalette.TextSecondary,
            maxLines = 2,
        )

        val fpsOpts = listOf(0, 60, 90, 100, 120)
        val fpsIdx = fpsOpts.indexOf(targetFps).let { if (it >= 0) it else 0 }
        OpalSegmentedRow(
            options = listOf(stringResource(R.string.common_auto), "60Hz", "90Hz", "100Hz", "120Hz"),
            selectedIndex = fpsIdx,
            onSelect = { onSelectTargetFps(fpsOpts[it]) },
        )

        Box(modifier = Modifier.fillMaxWidth().height(0.75.dp).background(OpalPalette.DividerColor))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .let { base ->
                    if (onOpenResolutionSettings != null) base.clickable(onClick = onOpenResolutionSettings) else base
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                OpalText(
                    text = stringResource(if (onOpenResolutionSettings != null) R.string.taskbar_cc_custom_res else R.string.taskbar_cc_canvas_res),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                OpalText(
                    text = if (onOpenResolutionSettings != null) {
                        stringResource(R.string.taskbar_cc_res_ext_sub, canvasW, canvasH)
                    } else {
                        stringResource(R.string.taskbar_cc_res_local_sub, canvasW, canvasH)
                    },
                    fontSize = 10.sp,
                    color = OpalPalette.TextSecondary,
                    maxLines = 2,
                )
            }
            if (onOpenResolutionSettings != null) {
                Spacer(Modifier.width(8.dp))
                OpalButton(
                    label = stringResource(R.string.common_switch),
                    compact = true,
                    filled = false,
                    accent = OpalPalette.AccentBlue,
                    onClick = onOpenResolutionSettings,
                )
            }
        }

        Box(modifier = Modifier.fillMaxWidth().height(0.75.dp).background(OpalPalette.DividerColor))
        OpalText(
            text = stringResource(R.string.taskbar_cc_clarity),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = OpalPalette.TextSecondary,
        )
        OpalSegmentedRow(
            options = listOf(
                stringResource(R.string.taskbar_cc_clarity_compat),
                stringResource(R.string.taskbar_cc_clarity_balanced),
                stringResource(R.string.taskbar_cc_clarity_native),
            ),
            selectedIndex = windowSupersampleMode.coerceIn(
                BridgeProtocol.WindowSupersample.COMPAT,
                BridgeProtocol.WindowSupersample.NATIVE_1X,
            ),
            onSelect = onSelectWindowSupersample,
        )
    }

    if (isExternalMonitor || showHostScreenToggle) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(infoCardShape)
                .background(OpalPalette.ChipFill)
                .border(0.75.dp, OpalPalette.BorderHairline, infoCardShape)
                .padding(horizontal = 11.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (isExternalMonitor) {
                OpalText(
                    text = stringResource(R.string.taskbar_cc_ui_scale),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.TextSecondary,
                )
                val scaleOpts = listOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
                val scaleIdx = scaleOpts.indexOfFirst { abs(it - externalUiScale) < 0.08f }.let { if (it >= 0) it else 1 }
                OpalSegmentedRow(
                    options = listOf("100%", "125%", "150%", "175%", "200%"),
                    selectedIndex = scaleIdx,
                    onSelect = { onSelectUiScale(scaleOpts[it]) },
                )

                OpalText(
                    text = stringResource(R.string.taskbar_cc_mouse_target),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.TextSecondary,
                )
                OpalSegmentedRow(
                    options = listOf(
                        stringResource(R.string.display_mouse_opt_local),
                        stringResource(R.string.display_mouse_ext_short),
                    ),
                    selectedIndex = mouseTargetMode.coerceIn(AppPrefs.MOUSE_TARGET_LOCAL, AppPrefs.MOUSE_TARGET_EXTERNAL),
                    onSelect = onSelectMouseTarget,
                )

                if (!isRemoteCast) {
                    Box(modifier = Modifier.fillMaxWidth().height(0.75.dp).background(OpalPalette.DividerColor))
                    WiredDisplayRotationOptions()
                }
            }

            if (showHostScreenToggle) {
                if (isExternalMonitor) {
                    Box(modifier = Modifier.fillMaxWidth().height(0.75.dp).background(OpalPalette.DividerColor))
                }
                OpalSwitchRow(
                    title = stringResource(R.string.display_auto_blackout_title),
                    subtitle = if (hostScreenOff) {
                        stringResource(R.string.display_screen_off_sub_on)
                    } else {
                        stringResource(R.string.display_auto_blackout_sub)
                    },
                    checked = autoBlackoutOnCast,
                    onCheckedChange = onToggleAutoBlackout,
                )
            }
        }
    }
}

/**
 * Tab 3 (`Desktop`) of the 4-Tab Workstation Control Center:
 * Global Top Menu Bar toggle (applies across all 5 slots), Dock customization (single source of truth
 * with DeX Settings, enforcing Top Bar <-> Top Dock exclusion), Widgets, Theme & Wallpapers.
 */
@Composable
internal fun ControlCenterDesktopTab(
    topBarVisible: Boolean,
    dockVisible: Boolean,
    dockCustom: DockCustomizationConfig,
    isWidgetEditMode: Boolean,
    themeMode: Int,
    wallpaperPreset: Int,
    infoCardShape: RoundedCornerShape,
    onToggleTopBarVisible: (Boolean) -> Unit,
    onToggleDockVisible: (Boolean) -> Unit,
    onSelectDockPosition: (DockPosition) -> Unit,
    onToggleDockOrbMode: (Boolean) -> Unit,
    onToggleDockAutoHide: (Boolean) -> Unit,
    onSelectDockSizePreset: (DockSizePreset) -> Unit,
    onSelectDockGlassStyle: (DockGlassStyle) -> Unit,
    onResetDockStyle: () -> Unit,
    onOpenWidgetStore: () -> Unit,
    onToggleWidgetEditMode: () -> Unit,
    onSelectThemeMode: (Int) -> Unit,
    onSelectWallpaper: (Int) -> Unit,
    onPickCustomWallpaper: () -> Unit,
) {
    val ctx = LocalContext.current
    val isDark = OpalPalette.isDark
    val wallpaperColors = if (isDark) {
        listOf(
            Pair(stringResource(R.string.display_wp_dark_0), listOf(Color(0xFF142842), Color(0xFF2A9D8F))),
            Pair(stringResource(R.string.display_wp_dark_1), listOf(Color(0xFF2B2752), Color(0xFFE07A5F))),
            Pair(stringResource(R.string.display_wp_dark_2), listOf(Color(0xFF0E293D), Color(0xFF38BDF8))),
            Pair(stringResource(R.string.display_wp_dark_3), listOf(Color(0xFF1C1F26), Color(0xFF4B5563))),
        )
    } else {
        listOf(
            Pair(stringResource(R.string.display_wp_light_0), listOf(Color(0xFFC8DEFB), Color(0xFF60A5FA))),
            Pair(stringResource(R.string.display_wp_light_1), listOf(Color(0xFFFBDCE8), Color(0xFFF472B6))),
            Pair(stringResource(R.string.display_wp_light_2), listOf(Color(0xFFBFE7F4), Color(0xFF38BDF8))),
            Pair(stringResource(R.string.display_wp_light_3), listOf(Color(0xFFE9EEF6), Color(0xFFCBD5E1))),
        )
    }

    val effectivePos = DockCustomizationStore.resolveEffectivePosition(
        position = dockCustom.position,
        orbMode = dockCustom.orbMode,
        topBarVisible = topBarVisible,
    )
    val canChangePos = DockCustomizationStore.canChangePosition(dockVisible, dockCustom.orbMode)
    val isDefaultDock = dockVisible &&
        !dockCustom.orbMode &&
        !dockCustom.autoHide &&
        dockCustom.position == DockPosition.BOTTOM &&
        dockCustom.sizePreset == DockSizePreset.STANDARD &&
        dockCustom.glassStyle == DockGlassStyle.BALANCED

    // 1. Workstation Bars Card (Global Top Menu Bar + Dock)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(infoCardShape)
            .background(OpalPalette.ChipFill)
            .border(0.75.dp, OpalPalette.BorderHairline, infoCardShape)
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(
                text = stringResource(R.string.taskbar_cc_bars_title),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextPrimary,
            )
            if (!isDefaultDock) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(OpalPalette.ChipActiveFill)
                        .clickable(onClick = onResetDockStyle)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    OpalText(
                        text = stringResource(R.string.common_restore_defaults),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OpalPalette.AccentBlue,
                    )
                }
            }
        }

        OpalSwitchRow(
            title = stringResource(R.string.topbar_switch_title),
            subtitle = stringResource(R.string.topbar_switch_sub),
            checked = topBarVisible,
            onCheckedChange = onToggleTopBarVisible,
        )

        Box(modifier = Modifier.fillMaxWidth().height(0.75.dp).background(OpalPalette.DividerColor))
        OpalSwitchRow(
            title = stringResource(R.string.taskbar_cc_dock_visible),
            subtitle = stringResource(
                if (dockVisible) R.string.taskbar_cc_dock_visible_on else R.string.taskbar_cc_dock_visible_off,
            ),
            checked = dockVisible,
            onCheckedChange = onToggleDockVisible,
        )

        if (dockVisible) {
            Box(modifier = Modifier.fillMaxWidth().height(0.75.dp).background(OpalPalette.DividerColor))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                OpalText(
                    text = stringResource(R.string.dock_edge_label),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (canChangePos) OpalPalette.TextSecondary else OpalPalette.TextMuted,
                )
                if (!canChangePos) {
                    OpalStatusBadge(
                        label = stringResource(R.string.dock_edge_orb_locked),
                        color = OpalPalette.AccentAmber,
                    )
                } else if (topBarVisible) {
                    OpalStatusBadge(
                        label = stringResource(R.string.topbar_blocks_top_dock_badge),
                        color = OpalPalette.AccentCyan,
                    )
                }
            }
            val topIndex = DockPosition.entries.indexOf(DockPosition.TOP)
            val disabledPosIndices = when {
                !canChangePos -> DockPosition.entries.indices.toSet()
                topBarVisible -> setOf(topIndex)
                else -> emptySet()
            }
            Box(modifier = Modifier.fillMaxWidth().alpha(if (canChangePos) 1f else 0.45f)) {
                OpalSegmentedRow(
                    options = listOf(
                        stringResource(R.string.dock_edge_bottom),
                        stringResource(R.string.dock_edge_top),
                        stringResource(R.string.dock_edge_left),
                        stringResource(R.string.dock_edge_right),
                    ),
                    selectedIndex = DockPosition.entries.indexOf(effectivePos).coerceAtLeast(0),
                    disabledIndices = disabledPosIndices,
                    onDisabledSelect = { idx ->
                        if (canChangePos && topBarVisible && idx == topIndex) {
                            Toast.makeText(
                                ctx,
                                ctx.getString(R.string.topbar_blocks_top_dock_toast),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    onSelect = { idx ->
                        val pos = DockPosition.entries.getOrElse(idx) { DockPosition.BOTTOM }
                        onSelectDockPosition(pos)
                    },
                )
            }

            OpalSwitchRow(
                title = stringResource(R.string.dock_orb_mode_title),
                subtitle = "",
                checked = dockCustom.orbMode,
                onCheckedChange = onToggleDockOrbMode,
            )
            if (!dockCustom.orbMode) {
                OpalSwitchRow(
                    title = stringResource(R.string.dock_auto_hide_title),
                    subtitle = "",
                    checked = dockCustom.autoHide,
                    onCheckedChange = onToggleDockAutoHide,
                )
            }

            Box(modifier = Modifier.fillMaxWidth().height(0.75.dp).background(OpalPalette.DividerColor))
            OpalText(
                text = stringResource(R.string.taskbar_cc_dock_scale),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextSecondary,
            )
            OpalSegmentedRow(
                options = listOf(
                    stringResource(R.string.dock_size_compact),
                    stringResource(R.string.dock_size_standard),
                    stringResource(R.string.dock_size_large),
                ),
                selectedIndex = DockSizePreset.entries.indexOf(dockCustom.sizePreset).coerceAtLeast(1),
                onSelect = { idx ->
                    onSelectDockSizePreset(DockSizePreset.entries.getOrElse(idx) { DockSizePreset.STANDARD })
                },
            )

            OpalText(
                text = stringResource(R.string.dock_glass_style_label),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextSecondary,
            )
            OpalSegmentedRow(
                options = listOf(
                    stringResource(R.string.dock_glass_clear),
                    stringResource(R.string.dock_glass_balanced),
                    stringResource(R.string.dock_glass_frosted),
                ),
                selectedIndex = DockGlassStyle.entries.indexOf(dockCustom.glassStyle).coerceAtLeast(1),
                onSelect = { idx ->
                    onSelectDockGlassStyle(DockGlassStyle.entries.getOrElse(idx) { DockGlassStyle.BALANCED })
                },
            )
        }
    }

    // 2. Desktop Widgets & Layout Edit Quick Tiles
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ControlBentoTile(
            title = stringResource(R.string.topbar_menu_widget_store),
            subtitle = "",
            active = false,
            accent = OpalPalette.AccentBlue,
            iconContent = { tint ->
                OpalGlyphIcon(glyph = ChromeGlyph.APPS_GRID, tint = tint, size = 14.dp)
            },
            onClick = onOpenWidgetStore,
            modifier = Modifier.weight(1f),
        )
        ControlBentoTile(
            title = stringResource(R.string.topbar_menu_edit_desktop),
            subtitle = if (isWidgetEditMode) stringResource(R.string.desktop_editing_badge) else "",
            active = isWidgetEditMode,
            accent = OpalPalette.AccentEmerald,
            iconContent = { tint ->
                OpalGlyphIcon(glyph = ChromeGlyph.HOME_DESKTOP, tint = tint, size = 14.dp)
            },
            onClick = onToggleWidgetEditMode,
            modifier = Modifier.weight(1f),
        )
    }

    // 3. Appearance Theme & Wallpaper Presets
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        OpalText(
            text = stringResource(R.string.taskbar_cc_theme),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = OpalPalette.TextSecondary,
        )
        OpalSegmentedRow(
            options = listOf(
                stringResource(R.string.common_light),
                stringResource(R.string.common_follow_system),
                stringResource(R.string.common_dark),
            ),
            selectedIndex = themeMode.coerceIn(AppPrefs.THEME_LIGHT, AppPrefs.THEME_DARK),
            onSelect = onSelectThemeMode,
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(
                text = stringResource(R.string.taskbar_cc_wallpaper),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextSecondary,
            )
            OpalText(
                text = stringResource(R.string.taskbar_cc_pick_gallery),
                fontSize = 11.sp,
                color = OpalPalette.AccentBlue,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onPickCustomWallpaper)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.fillMaxWidth()) {
            wallpaperColors.forEachIndexed { idx, (name, grad) ->
                val selected = idx == wallpaperPreset
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSelectWallpaper(idx) }
                        .padding(vertical = 2.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(30.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Brush.linearGradient(grad))
                            .border(
                                width = if (selected) 1.6.dp else 0.7.dp,
                                color = if (selected) OpalPalette.AccentBlue else OpalPalette.BorderSubtle,
                                shape = RoundedCornerShape(9.dp),
                            ),
                    )
                    Spacer(Modifier.height(3.dp))
                    OpalText(
                        text = name,
                        fontSize = 10.sp,
                        color = if (selected) OpalPalette.TextPrimary else OpalPalette.TextMuted,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
