package io.github.lengsukq.opaldesk.compositor

import android.content.Context
import android.media.AudioManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.DockCustomizationConfig
import io.github.lengsukq.opaldesk.prefs.DockGlassStyle
import io.github.lengsukq.opaldesk.prefs.DockPosition
import io.github.lengsukq.opaldesk.prefs.DockSizePreset
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import io.github.lengsukq.opaldesk.settings.DexSettingsCategory
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalGlassSlider
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalSegmentedRow
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface
import kotlinx.coroutines.delay

/** Pure JVM-testable mapping from Control Center tab index (0..3) to DeX Settings deep-link category. */
fun resolveDexSettingsCategoryForControlTab(tabIndex: Int): DexSettingsCategory = when (tabIndex) {
    1 -> DexSettingsCategory.WINDOWS
    2 -> DexSettingsCategory.DISPLAY_CAST
    3 -> DexSettingsCategory.DOCK
    else -> DexSettingsCategory.APPEARANCE
}

/**
 * 4-Tab Workstation Liquid Glass Control Center Popover (`Quick` | `Windows` | `Display` | `Desktop`):
 * - Compact status header + `?` guide shortcut
 * - Top segmented tab bar directly beneath header (zero wasted vertical space)
 * - Context-aware `DeX Settings` | `Console` | `Exit DeX` footer
 */
@Composable
fun MacControlCenterPopover(
    tray: SystemTrayInfo,
    totalWindows: Int,
    focusedWindowId: Int = -1,
    canvasW: Int = 1920,
    canvasH: Int = 1200,
    displaySummary: String,
    inputBackendLabel: String,
    targetFps: Int,
    actualRefreshHz: Int = 60,
    maxSupportedRefreshHz: Int = 60,
    windowSupersampleMode: Int = BridgeProtocol.WindowSupersample.COMPAT,
    isRemoteCast: Boolean = false,
    externalUiScale: Float,
    themeMode: Int,
    wallpaperPreset: Int,
    mouseTargetMode: Int,
    isExternalMonitor: Boolean,
    hostScreenOff: Boolean,
    autoBlackoutOnCast: Boolean = false,
    rootEnhanced: Boolean = false,
    showHostScreenToggle: Boolean,
    showRemoteMediaSection: Boolean = false,
    showPhoneTrackpadSection: Boolean = false,
    phoneTrackpadVisible: Boolean = false,
    showAutoTrackpadSwitch: Boolean = false,
    autoShowPhoneTrackpad: Boolean = true,
    topBarVisible: Boolean = false,
    dockVisible: Boolean = true,
    dockCustom: DockCustomizationConfig = DockCustomizationConfig(),
    isWidgetEditMode: Boolean = false,
    dexImeDisplayMode: Int = BridgeProtocol.DexImeDisplayMode.AUTO,
    maxHeight: Dp = 580.dp,
    initialTab: Int = 0,
    onToggleTopBarVisible: (Boolean) -> Unit = {},
    onToggleDockVisible: (Boolean) -> Unit = {},
    onSelectDockPosition: (DockPosition) -> Unit = {},
    onToggleDockOrbMode: (Boolean) -> Unit = {},
    onToggleDockAutoHide: (Boolean) -> Unit = {},
    onSelectDockSizePreset: (DockSizePreset) -> Unit = {},
    onSelectDockGlassStyle: (DockGlassStyle) -> Unit = {},
    onResetDockStyle: () -> Unit = {},
    onOpenSystemSettings: ((String) -> Unit)? = null,
    onTogglePhoneTrackpad: () -> Unit = {},
    onToggleAutoPhoneTrackpad: (Boolean) -> Unit = {},
    onSelectTargetFps: (Int) -> Unit = {},
    onSelectWindowSupersample: (Int) -> Unit = {},
    onSelectUiScale: (Float) -> Unit = {},
    onToggleHostScreenPower: (Boolean) -> Unit,
    onToggleAutoBlackout: (Boolean) -> Unit = {},
    onSelectThemeMode: (Int) -> Unit = {},
    onSelectWallpaper: (Int) -> Unit = {},
    onPickCustomWallpaper: () -> Unit = {},
    onSelectMouseTarget: (Int) -> Unit = {},
    onOpenDpiSettings: () -> Unit = {},
    onOpenResolutionSettings: (() -> Unit)? = null,
    onToggleExternalImeSync: (Boolean) -> Unit = {},
    onOpenImeSettings: () -> Unit = {},
    onOpenKeyboardShortcuts: () -> Unit = {},
    onOpenExpose: () -> Unit = {},
    onApplyTilingLayout: (WindowTilingLayout) -> Unit = {},
    onMinimizeAll: () -> Unit = {},
    onCloseAll: () -> Unit = {},
    onOpenWidgetStore: () -> Unit = {},
    onToggleWidgetEditMode: () -> Unit = {},
    onOpenFeatureGuide: () -> Unit = {},
    onOpenDexSettings: (DexSettingsCategory) -> Unit = {},
    onDismissPopover: () -> Unit = {},
    onOpenConsole: () -> Unit,
    onExitDesktop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val audioMgr = remember(ctx) { ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val maxVolume = remember(audioMgr) {
        (try { audioMgr?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } catch (_: Throwable) { null } ?: 15).coerceAtLeast(1)
    }
    var mediaVolume by remember(audioMgr) {
        mutableIntStateOf(
            (try { audioMgr?.getStreamVolume(AudioManager.STREAM_MUSIC) } catch (_: Throwable) { null } ?: (maxVolume / 2))
                .coerceIn(0, maxVolume),
        )
    }
    var lastNonZeroVolume by remember { mutableIntStateOf(mediaVolume.coerceAtLeast(1)) }
    var screenBrightness by remember(ctx) { mutableStateOf(ControlCenterActions.readInitialBrightness(ctx)) }
    var brightnessAuto by remember(ctx) { mutableStateOf(ControlCenterActions.isBrightnessAutomatic(ctx)) }
    var orientationMode by remember(ctx) { mutableIntStateOf(ControlCenterActions.readOrientationMode(ctx)) }
    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 3)) }
    var showMoreTiling by remember { mutableStateOf(false) }
    var showRemoteAdvanced by remember { mutableStateOf(false) }

    fun applyMediaVolume(target: Int) {
        val clamped = target.coerceIn(0, maxVolume)
        mediaVolume = clamped
        if (clamped > 0) lastNonZeroVolume = clamped
        try {
            audioMgr?.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0)
        } catch (_: Throwable) {
        }
    }

    LaunchedEffect(audioMgr) {
        while (true) {
            delay(750L)
            val latest = runCatching { audioMgr?.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
            if (latest != null && latest != mediaVolume) {
                mediaVolume = latest.coerceIn(0, maxVolume)
                if (mediaVolume > 0) lastNonZeroVolume = mediaVolume
            }
        }
    }

    val shape = RoundedCornerShape(22.dp)
    val infoCardShape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .widthIn(max = 360.dp)
            .fillMaxWidth()
            .heightIn(max = maxHeight.coerceAtMost(580.dp))
            .liquidGlassSurface(
                shape = shape,
                fill = OpalPalette.LiquidPopoverFill,
                rim = OpalPalette.LiquidGlassRim,
                elevation = 28.dp,
            )
            .pointerInput(Unit) { detectTapGestures {} }
            .padding(12.dp),
    ) {
        // Header: Title + Live Window Pill + Status Summary + Compact Guide Trigger
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 3.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                OpalText(text = stringResource(R.string.taskbar_cc_title), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(OpalPalette.ChipFill)
                        .padding(horizontal = 7.dp, vertical = 2.5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (totalWindows > 0) OpalPalette.AccentEmerald else OpalPalette.TextMuted),
                    )
                    OpalText(
                        text = if (totalWindows > 0) {
                            stringResource(R.string.dash_hero_window_count, totalWindows)
                        } else {
                            stringResource(R.string.common_ready)
                        },
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OpalPalette.AccentCyan,
                        maxLines = 1,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val batLabel = if (tray.charging) "⚡${tray.batteryPct}%" else "${tray.batteryPct}%"
                val summaryText = if (displaySummary.isNotBlank()) "$displaySummary · $batLabel" else "$inputBackendLabel · $batLabel"
                OpalText(
                    text = summaryText,
                    fontSize = 10.sp,
                    color = OpalPalette.TextSecondary,
                    maxLines = 1,
                    modifier = Modifier.widthIn(max = 152.dp),
                )
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(OpalPalette.ChipFill)
                        .border(0.7.dp, OpalPalette.BorderHairline, CircleShape)
                        .clickable(onClick = onOpenFeatureGuide),
                    contentAlignment = Alignment.Center,
                ) {
                    OpalText(
                        text = "?",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = OpalPalette.AccentCyan,
                    )
                }
            }
        }

        // Top 4-Tab Bar directly beneath Header
        Spacer(Modifier.height(8.dp))
        OpalSegmentedRow(
            options = listOf(
                stringResource(R.string.taskbar_cc_tab_quick),
                stringResource(R.string.taskbar_cc_tab_windows),
                stringResource(R.string.taskbar_cc_tab_display),
                stringResource(R.string.taskbar_cc_tab_desktop),
            ),
            selectedIndex = selectedTab,
            onSelect = { selectedTab = it },
        )

        Spacer(Modifier.height(9.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (selectedTab) {
                0 -> ControlCenterQuickTab(
                    tray = tray,
                    selectedTabKey = selectedTab,
                    focusedWindowId = focusedWindowId,
                    audioMgr = audioMgr,
                    mediaVolume = mediaVolume,
                    maxVolume = maxVolume,
                    lastNonZeroVolume = lastNonZeroVolume,
                    screenBrightness = screenBrightness,
                    brightnessAuto = brightnessAuto,
                    orientationMode = orientationMode,
                    isExternalMonitor = isExternalMonitor,
                    hostScreenOff = hostScreenOff,
                    rootEnhanced = rootEnhanced,
                    showHostScreenToggle = showHostScreenToggle,
                    showRemoteMediaSection = showRemoteMediaSection,
                    showPhoneTrackpadSection = showPhoneTrackpadSection,
                    phoneTrackpadVisible = phoneTrackpadVisible,
                    showAutoTrackpadSwitch = showAutoTrackpadSwitch,
                    autoShowPhoneTrackpad = autoShowPhoneTrackpad,
                    dexImeDisplayMode = dexImeDisplayMode,
                    showRemoteAdvanced = showRemoteAdvanced,
                    infoCardShape = infoCardShape,
                    onOpenSystemSettings = onOpenSystemSettings,
                    onChangeOrientationMode = { next ->
                        orientationMode = next
                        ControlCenterActions.applyOrientationMode(ctx, next)
                    },
                    onToggleHostScreenPower = onToggleHostScreenPower,
                    onTogglePhoneTrackpad = onTogglePhoneTrackpad,
                    onToggleExternalImeSync = onToggleExternalImeSync,
                    onApplyMediaVolume = ::applyMediaVolume,
                    onSetBrightnessAuto = {
                        brightnessAuto = true
                        ControlCenterActions.applyWindowBrightness(ctx, -1f)
                    },
                    onChangeBrightness = { v ->
                        brightnessAuto = false
                        screenBrightness = v
                        ControlCenterActions.applyWindowBrightness(ctx, v)
                    },
                    onToggleRemoteAdvanced = { showRemoteAdvanced = !showRemoteAdvanced },
                    onToggleAutoPhoneTrackpad = onToggleAutoPhoneTrackpad,
                    onDismissPopover = onDismissPopover,
                )

                1 -> ControlCenterWindowsTab(
                    totalWindows = totalWindows,
                    canvasW = canvasW,
                    canvasH = canvasH,
                    showMoreTiling = showMoreTiling,
                    onToggleMoreTiling = { showMoreTiling = !showMoreTiling },
                    onApplyTilingLayout = onApplyTilingLayout,
                    onOpenExpose = onOpenExpose,
                    onMinimizeAll = onMinimizeAll,
                    onCloseAll = onCloseAll,
                    onOpenDpiSettings = onOpenDpiSettings,
                    onOpenImeSettings = onOpenImeSettings,
                    onOpenKeyboardShortcuts = onOpenKeyboardShortcuts,
                )

                2 -> ControlCenterDisplayTab(
                    canvasW = canvasW,
                    canvasH = canvasH,
                    targetFps = targetFps,
                    actualRefreshHz = actualRefreshHz,
                    maxSupportedRefreshHz = maxSupportedRefreshHz,
                    windowSupersampleMode = windowSupersampleMode,
                    isRemoteCast = isRemoteCast,
                    externalUiScale = externalUiScale,
                    mouseTargetMode = mouseTargetMode,
                    isExternalMonitor = isExternalMonitor,
                    hostScreenOff = hostScreenOff,
                    autoBlackoutOnCast = autoBlackoutOnCast,
                    showHostScreenToggle = showHostScreenToggle,
                    infoCardShape = infoCardShape,
                    onSelectTargetFps = onSelectTargetFps,
                    onSelectWindowSupersample = onSelectWindowSupersample,
                    onOpenResolutionSettings = onOpenResolutionSettings,
                    onToggleAutoBlackout = onToggleAutoBlackout,
                    onSelectUiScale = onSelectUiScale,
                    onSelectMouseTarget = onSelectMouseTarget,
                )

                else -> ControlCenterDesktopTab(
                    topBarVisible = topBarVisible,
                    dockVisible = dockVisible,
                    dockCustom = dockCustom,
                    isWidgetEditMode = isWidgetEditMode,
                    themeMode = themeMode,
                    wallpaperPreset = wallpaperPreset,
                    infoCardShape = infoCardShape,
                    onToggleTopBarVisible = onToggleTopBarVisible,
                    onToggleDockVisible = onToggleDockVisible,
                    onSelectDockPosition = onSelectDockPosition,
                    onToggleDockOrbMode = onToggleDockOrbMode,
                    onToggleDockAutoHide = onToggleDockAutoHide,
                    onSelectDockSizePreset = onSelectDockSizePreset,
                    onSelectDockGlassStyle = onSelectDockGlassStyle,
                    onResetDockStyle = onResetDockStyle,
                    onOpenWidgetStore = onOpenWidgetStore,
                    onToggleWidgetEditMode = onToggleWidgetEditMode,
                    onSelectThemeMode = onSelectThemeMode,
                    onSelectWallpaper = onSelectWallpaper,
                    onPickCustomWallpaper = onPickCustomWallpaper,
                )
            }
        }

        // Bottom 3-Button Workstation Footer (DeX Settings deep-links active tab category)
        Spacer(Modifier.height(9.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            OpalButton(
                label = stringResource(R.string.taskbar_cc_dex_settings),
                compact = true,
                filled = false,
                accent = OpalPalette.AccentBlue,
                onClick = { onOpenDexSettings(resolveDexSettingsCategoryForControlTab(selectedTab)) },
                modifier = Modifier.weight(1.05f),
            )
            OpalButton(
                label = stringResource(R.string.taskbar_cc_console),
                compact = true,
                filled = false,
                onClick = onOpenConsole,
                modifier = Modifier.weight(0.95f),
            )
            OpalButton(
                label = stringResource(R.string.taskbar_cc_exit_dex),
                compact = true,
                filled = false,
                accent = OpalPalette.AccentDanger,
                onClick = onExitDesktop,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
internal fun ControlBentoTile(
    title: String,
    subtitle: String,
    active: Boolean,
    accent: Color,
    iconContent: @Composable (tint: Color) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tileShape = RoundedCornerShape(14.dp)
    Row(
        modifier = modifier
            .clip(tileShape)
            .background(if (active) accent.copy(alpha = 0.15f) else OpalPalette.ChipFill)
            .border(
                width = 0.8.dp,
                color = if (active) accent.copy(alpha = 0.44f) else OpalPalette.BorderHairline,
                shape = tileShape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(if (active) accent else OpalPalette.ChipActiveFill),
            contentAlignment = Alignment.Center,
        ) {
            iconContent(if (active) Color.White else OpalPalette.TextSecondary)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            OpalText(
                text = title,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextPrimary,
                maxLines = 1,
            )
            if (subtitle.isNotBlank()) {
                OpalText(
                    text = subtitle,
                    fontSize = 10.sp,
                    color = if (active) accent else OpalPalette.TextSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun ControlCompactSliderRow(
    label: String,
    valueText: String,
    actionLabel: String,
    actionActive: Boolean,
    actionAccent: Color,
    onActionClick: () -> Unit,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OpalText(text = label, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                OpalText(text = valueText, fontSize = 10.5.sp, color = OpalPalette.TextSecondary)
            }
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (actionActive) actionAccent.copy(alpha = 0.16f) else OpalPalette.ChipActiveFill)
                    .clickable(onClick = onActionClick)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                OpalText(
                    text = actionLabel,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (actionActive) actionAccent else OpalPalette.TextSecondary,
                )
            }
        }
        OpalGlassSlider(
            value = value,
            valueRange = valueRange,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
