package io.github.lengsukq.opaldesk.settings

import io.github.lengsukq.opaldesk.ui.settingSearchHighlight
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.compositor.WorkspaceUiState
import io.github.lengsukq.opaldesk.compositor.DockAppearancePolicy
import io.github.lengsukq.opaldesk.ui.OpalNumericControl
import io.github.lengsukq.opaldesk.external.SlotResolutionPolicy
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import androidx.compose.ui.res.stringResource
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.DockCustomizationStore
import io.github.lengsukq.opaldesk.prefs.DockGlassStyle
import io.github.lengsukq.opaldesk.prefs.DockPosition
import io.github.lengsukq.opaldesk.prefs.DockSizePreset
import io.github.lengsukq.opaldesk.prefs.OpalLocalePolicy
import io.github.lengsukq.opaldesk.prefs.ProfileConfigStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.ui.CastAudioQualitySetting
import io.github.lengsukq.opaldesk.ui.PeerAv1Setting
import io.github.lengsukq.opaldesk.ui.CastBlackoutModeSetting
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalGlassSlider
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalSegmentedRow
import io.github.lengsukq.opaldesk.ui.OpalStatusBadge
import io.github.lengsukq.opaldesk.ui.OpalSwitchRow
import io.github.lengsukq.opaldesk.ui.OpalText
import kotlin.math.roundToInt

@Composable
internal fun DexAppearanceSettingsSection(
    bridge: BridgeClient,
    uiState: WorkspaceUiState,
    isZh: Boolean,
    onPickCustomWallpaper: () -> Unit,
    onOpenWidgetStore: () -> Unit,
    onToggleWidgetEdit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val languagePref by AppPrefs.languagePrefFlow.collectAsState()
    val profileState by ProfileConfigStore.stateFlow.collectAsState()
    val scene by bridge.sceneFlow.collectAsState()

    DexThemeWallpaperSection(isZh, onPickCustomWallpaper)

    // 2. Desktop Profile Slots (Slot 0..4)
    DexSettingsGroupCard(
        settingId = SettingId.PROFILE_SLOTS,
        title = SettingId.PROFILE_SLOTS.title(isZh),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            profileState.slots.forEach { slot ->
                val active = slot.id == profileState.activeSlotId
                DexSettingsInlineChip(
                    label = "${slot.id + 1}",
                    selected = active,
                    onClick = {
                        bridge.switchProfileSlotAndApplyDisplayAsync(ctx, slot.id) { loaded ->
                            Toast.makeText(
                                ctx,
                                if (isZh) "已切换到插槽 ${loaded.id + 1} · ${loaded.name}" else "Switched to Slot ${loaded.id + 1} · ${loaded.name}",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        val activeSlot = profileState.activeSavedSlot
        val slotResBadge = SlotResolutionPolicy.formatSlotResolutionBadge(activeSlot, isZh, compact = true)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                OpalText(
                    text = if (isZh) "当前插槽：${activeSlot.id + 1} · ${activeSlot.name}" else "Active Slot: ${activeSlot.id + 1} · ${activeSlot.name}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                OpalText(
                    text = if (profileState.hasUnsavedChanges) {
                        if (isZh) "$slotResBadge · 有未保存的实时调整" else "$slotResBadge · Unsaved live tweaks"
                    } else {
                        if (isZh) "$slotResBadge · 已保存 ${activeSlot.savedLayout.size} 个窗口布局" else "$slotResBadge · ${activeSlot.savedLayout.size} saved windows"
                    },
                    fontSize = 11.5.sp,
                    color = if (profileState.hasUnsavedChanges) OpalPalette.AccentAmber else OpalPalette.TextSecondary,
                )
            }
            OpalButton(
                label = if (isZh) "保存到当前插槽" else "Save Slot",
                compact = true,
                filled = profileState.hasUnsavedChanges,
                enabled = !uiState.stage.busy,
                onClick = {
                    val mode = io.github.lengsukq.opaldesk.prefs.WorkspaceLaunchMode.valueOf(uiState.workMode.name)
                    val settled = uiState.memory.settled() &&
                        io.github.lengsukq.opaldesk.compositor.WorkspaceSnapshotPolicy.stable(scene, mode)
                    val desktop = scene.takeIf {
                        settled && !uiState.stageRequested && !uiState.multitaskRequested && it.windows.isNotEmpty()
                    }
                    val stage = if (settled) io.github.lengsukq.opaldesk.compositor.captureStageSlot(uiState, scene, ctx) else null
                    ProfileConfigStore.saveWorkingToSlot(
                        ctx = ctx,
                        targetSlotId = profileState.activeSlotId,
                        scene = desktop,
                        saveCurrentLayout = desktop != null || stage != null,
                        stageSnapshot = stage,
                        workspaceMode = mode,
                    )
                    Toast.makeText(
                        ctx,
                        if (isZh) "已保存到插槽 ${profileState.activeSlotId + 1}" else "Saved to Slot ${profileState.activeSlotId + 1}",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
        }
        OpalText(SettingId.STARTUP_MODE.title(isZh), modifier = Modifier.settingSearchHighlight(SettingId.STARTUP_MODE),
            fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        val modes = io.github.lengsukq.opaldesk.prefs.WorkspaceLaunchMode.entries
        OpalSegmentedRow(
            options = if (isZh) listOf("DeX 桌面", "台前调度", "多任务") else listOf("DeX", "Stage", "Multitask"),
            selectedIndex = modes.indexOf(activeSlot.startupMode).coerceAtLeast(0),
            onSelect = { index -> modes.getOrNull(index)?.let {
                ProfileConfigStore.persistSlotStartupMode(ctx, activeSlot.id, it)
            } },
        )
        OpalText(if (isZh) "保存到当前插槽，下次启动时生效；快捷入口可临时选择其他模式。"
            else "Saved to this slot for the next launch. A quick entry can override it once.",
            fontSize = 11.sp, color = OpalPalette.TextSecondary)
        io.github.lengsukq.opaldesk.ui.WorkspaceMemoryButton(
            slot = activeSlot,
            initialMode = io.github.lengsukq.opaldesk.prefs.WorkspaceLaunchMode.valueOf(uiState.workMode.name),
            modifier = Modifier.settingSearchHighlight(SettingId.AUTO_RESTORE),
        )
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.AUTO_MATCH),
            title = SettingId.AUTO_MATCH.title(isZh),
            subtitle = "",
            checked = profileState.autoMatchTargetSlot,
            onCheckedChange = { ProfileConfigStore.setAutoMatchTargetSlot(ctx, it) },
        )
    }

    // 3. Desktop Widgets & Quick Actions
    DexSettingsGroupCard(
        settingId = SettingId.WIDGETS,
        title = SettingId.WIDGETS.title(isZh),
    ) {
        DexSettingsActionRow(
            settingId = SettingId.WIDGET_STORE,
            title = SettingId.WIDGET_STORE.title(isZh),
            subtitle = "",
            actionLabel = if (isZh) "打开" else "Open",
            filled = true,
            onClick = {
                onDismiss()
                onOpenWidgetStore()
            },
        )
        DexSettingsDivider()
        DexSettingsActionRow(
            settingId = SettingId.EDIT_DESKTOP,
            title = SettingId.EDIT_DESKTOP.title(isZh),
            subtitle = "",
            actionLabel = if (uiState.isWidgetEditMode) {
                if (isZh) "退出编辑" else "Done"
            } else {
                if (isZh) "开始编辑" else "Edit"
            },
            accent = if (uiState.isWidgetEditMode) OpalPalette.AccentEmerald else OpalPalette.AccentCyan,
            onClick = {
                onDismiss()
                onToggleWidgetEdit()
            },
        )
    }

    // 4. App Language
    DexSettingsGroupCard(
        settingId = SettingId.LANGUAGE,
        title = SettingId.LANGUAGE.title(isZh),
    ) {
        val langOptions = listOf(OpalLocalePolicy.LANG_SYSTEM, OpalLocalePolicy.LANG_ZH_CN, OpalLocalePolicy.LANG_EN)
        val selectedIdx = langOptions.indexOf(OpalLocalePolicy.normalizeLanguagePref(languagePref)).coerceAtLeast(0)
        OpalSegmentedRow(
            options = if (isZh) listOf("跟随系统", "简体中文", "English") else listOf("System", "简体中文", "English"),
            selectedIndex = selectedIdx,
            onSelect = { idx ->
                val chosen = langOptions.getOrElse(idx) { OpalLocalePolicy.LANG_SYSTEM }
                if (chosen != OpalLocalePolicy.normalizeLanguagePref(languagePref)) {
                    OpalLocalePolicy.applyRuntimeLocale(ctx, chosen)
                }
            },
        )
    }
}

@Composable
internal fun DexDockSettingsSection(isZh: Boolean) {
    val ctx = LocalContext.current
    val config by DockCustomizationStore.observe(ctx).collectAsState()
    val dockVisible by AppPrefs.dockVisibleFlow.collectAsState()
    val topBarVisible by AppPrefs.topBarVisibleFlow.collectAsState()
    val canChangePosition = DockCustomizationStore.canChangePosition(dockVisible, config.orbMode)
    val effectivePos = DockCustomizationStore.resolveEffectivePosition(config.position, config.orbMode, topBarVisible)
    val disabledPositionIndices = if (canChangePosition && topBarVisible) {
        setOf(DockPosition.entries.indexOf(DockPosition.TOP))
    } else {
        emptySet()
    }

    // 1. Live Miniature Preview (Top Bar + Dock / Orb)
    DexDockLivePreviewCard(config = config, topBarVisible = topBarVisible, isZh = isZh)

    // 1.2 Single visibility entry in the layout editor.
    DexBarLayoutEditor(isZh)
    DexTopBarAppearanceSettings(isZh)

    // 1.5 Dock Enable & 4-Edge Position
    DexSettingsGroupCard(
        settingId = SettingId.DOCK_POSITION,
        title = SettingId.DOCK_POSITION.title(isZh),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(
                modifier = Modifier.settingSearchHighlight(SettingId.DOCK_EDGE),
                text = SettingId.DOCK_EDGE.title(isZh),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = if (canChangePosition) OpalPalette.TextSecondary else OpalPalette.TextMuted,
            )
            if (!canChangePosition) {
                OpalStatusBadge(
                    label = if (!dockVisible) {
                        if (isZh) "请在布局与工具栏中开启 Dock" else "Enable Dock in Layout & toolbars"
                    } else {
                        if (isZh) "小白点模式已启用" else "Orb mode active"
                    },
                    color = OpalPalette.AccentAmber,
                )
            } else if (topBarVisible) {
                OpalStatusBadge(
                    label = if (isZh) "顶栏开启时不可置顶" else "Top disabled with Top Bar",
                    color = OpalPalette.AccentAmber,
                )
            }
        }
        Box(modifier = Modifier.fillMaxWidth().alpha(if (canChangePosition) 1f else 0.42f)) {
            OpalSegmentedRow(
                options = if (isZh) listOf("底部", "顶部", "左侧", "右侧") else listOf("Bottom", "Top", "Left", "Right"),
                selectedIndex = DockPosition.entries.indexOf(effectivePos).coerceAtLeast(0),
                disabledIndices = disabledPositionIndices,
                onDisabledSelect = {
                    Toast.makeText(
                        ctx,
                        if (isZh) "已开启顶部菜单栏，Dock 不可置顶（关闭顶栏后可选择）"
                        else "Top Bar is active — turn it off to place Dock at Top",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
                onSelect = { idx ->
                    if (!canChangePosition) return@OpalSegmentedRow
                    val pos = DockPosition.entries.getOrElse(idx) { DockPosition.BOTTOM }
                    if (!DockCustomizationStore.setPositionIfAllowed(ctx, pos, topBarVisible)) {
                        Toast.makeText(
                            ctx,
                            if (isZh) "已开启顶部菜单栏，Dock 不可置顶（关闭顶栏后可选择）"
                            else "Top Bar is active — turn it off to place Dock at Top",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }
    }

    // Place daily controls before optional Orb customization.
    DexSettingsGroupCard(
        settingId = SettingId.DOCK_STYLE,
        title = SettingId.DOCK_STYLE.title(isZh),
    ) {
        OpalText(
            modifier = Modifier.settingSearchHighlight(SettingId.DOCK_SIZE),
            text = SettingId.DOCK_SIZE.title(isZh),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = OpalPalette.TextSecondary,
        )
        OpalSegmentedRow(
            options = if (isZh) listOf("紧凑", "标准", "大号") else listOf("Compact", "Standard", "Large"),
            selectedIndex = DockSizePreset.entries.indexOf(config.sizePreset),
            onSelect = { idx ->
                val preset = DockSizePreset.entries.getOrElse(idx) { DockSizePreset.STANDARD }
                DockCustomizationStore.selectSizePreset(ctx, preset)
            },
        )
        val dockScale by AppPrefs.dockScaleFlow.collectAsState()
        val effectiveScale = DockAppearancePolicy.effectiveScale(dockScale, config.sizePreset)
        OpalNumericControl(
            value = effectiveScale,
            range = DockAppearancePolicy.MIN_SCALE..DockAppearancePolicy.MAX_SCALE,
            defaultValue = DockAppearancePolicy.DEFAULT_SCALE, suffix = "%", displayFactor = 100f, decimals = 1,
            onCommit = { DockCustomizationStore.setCustomScale(ctx, it) },
        )
        Spacer(Modifier.height(4.dp))
        OpalText(
            modifier = Modifier.settingSearchHighlight(SettingId.DOCK_GLASS),
            text = SettingId.DOCK_GLASS.title(isZh),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = OpalPalette.TextSecondary,
        )
        DockFinishPreview(config, isZh) { style ->
            DockCustomizationStore.update(ctx) { it.copy(glassStyle = style) }
            AppPrefs.setDockOpacity(ctx, config.copy(glassStyle = style).toDockOpacity())
        }
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.DOCK_PILL),
            title = SettingId.DOCK_PILL.title(isZh),
            subtitle = "",
            checked = config.floatingStyle,
            onCheckedChange = { enabled ->
                DockCustomizationStore.update(ctx) { it.copy(floatingStyle = enabled) }
            },
        )
    }

    DexSettingsGroupCard(
        title = if (isZh) "Dock 行为" else "Dock Behavior",
    ) {
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.DOCK_HIDE),
            title = SettingId.DOCK_HIDE.title(isZh),
            subtitle = "",
            checked = config.autoHide,
            onCheckedChange = { enabled ->
                DockCustomizationStore.update(ctx) { it.copy(autoHide = enabled) }
            },
        )
        if (config.autoHide) {
            DexSettingsDivider()
            val delaySec = config.clampedAutoHideDelaySec()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                OpalText(
                    text = if (isZh) "自动隐藏时长（2–10 秒）" else "Auto-hide Delay (2–10s)",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                OpalStatusBadge(label = "${delaySec}s", color = OpalPalette.AccentBlue)
            }
            io.github.lengsukq.opaldesk.ui.OpalNumericControl(
                value = delaySec.toFloat(),
                range = io.github.lengsukq.opaldesk.compositor.DockAppearancePolicy.MIN_AUTO_HIDE_DELAY_SEC.toFloat()..
                    io.github.lengsukq.opaldesk.compositor.DockAppearancePolicy.MAX_AUTO_HIDE_DELAY_SEC.toFloat(),
                defaultValue = 3f, suffix = " s", step = 1f,
                onCommit = { next -> DockCustomizationStore.update(ctx) { it.copy(autoHideDelaySec = next.roundToInt()) } },
            )
        }
        DexSettingsDivider()
        // Keep the existing settings search target even though the controls now live under behavior.
        OpalText(
            modifier = Modifier.settingSearchHighlight(SettingId.DOCK_ELEMENTS),
            text = SettingId.DOCK_ELEMENTS.title(isZh),
            fontSize = 12.5.sp, color = OpalPalette.TextSecondary,
        )
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.DOCK_RUNNING),
            title = SettingId.DOCK_RUNNING.title(isZh),
            subtitle = "",
            checked = config.showRunningApps,
            onCheckedChange = { enabled ->
                DockCustomizationStore.update(ctx) { it.copy(showRunningApps = enabled) }
            },
        )
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.DOCK_DOTS),
            title = SettingId.DOCK_DOTS.title(isZh),
            subtitle = "",
            checked = config.showRunningDots,
            onCheckedChange = { enabled ->
                DockCustomizationStore.update(ctx) { it.copy(showRunningDots = enabled) }
            },
        )
    }
    // 2. Orb Mode (小白点模式 / 悬浮球) dedicated frosted glass card
    DexSettingsGroupCard(
        settingId = SettingId.ORB,
        title = SettingId.ORB.title(isZh),
    ) {
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.ORB_ENABLE),
            title = SettingId.ORB_ENABLE.title(isZh),
            subtitle = "",
            checked = config.orbMode,
            onCheckedChange = { enabled ->
                DockCustomizationStore.update(ctx) { it.copy(orbMode = enabled) }
            },
        )
        DexSettingsDivider()
        val orbOpacity = config.clampedOrbOpacity()
        val opacityPct = (orbOpacity * 100f).roundToInt().coerceIn(25, 100)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(
                modifier = Modifier.settingSearchHighlight(SettingId.ORB_OPACITY),
                text = SettingId.ORB_OPACITY.title(isZh),
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
            )
            OpalStatusBadge(label = "$opacityPct%", color = OpalPalette.AccentBlue)
        }
        io.github.lengsukq.opaldesk.ui.OpalNumericControl(
            value = orbOpacity, range = .25f..1f, defaultValue = .86f, suffix = "%", displayFactor = 100f, decimals = 1,
            onCommit = { next -> DockCustomizationStore.update(ctx) { it.copy(orbOpacity = next) } },
        )
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.ORB_SNAP),
            title = SettingId.ORB_SNAP.title(isZh),
            subtitle = "",
            checked = config.orbSnapToEdge,
            onCheckedChange = { enabled ->
                DockCustomizationStore.update(ctx) { it.copy(orbSnapToEdge = enabled) }
            },
        )
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.ORB_HOVER),
            title = SettingId.ORB_HOVER.title(isZh),
            subtitle = "",
            checked = config.orbHoverExpand,
            onCheckedChange = { enabled ->
                DockCustomizationStore.update(ctx) { it.copy(orbHoverExpand = enabled) }
            },
        )
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.ORB_DIM),
            title = SettingId.ORB_DIM.title(isZh),
            subtitle = "",
            checked = config.orbIdleDim,
            onCheckedChange = { enabled ->
                DockCustomizationStore.update(ctx) { it.copy(orbIdleDim = enabled) }
            },
        )
    }

    DexSettingsGroupCard(
        title = if (isZh) "恢复 Dock 设置" else "Restore Dock Settings",
    ) {
        var confirmReset by remember { mutableStateOf(false) }
        if (!confirmReset) {
            DexSettingsActionRow(
                settingId = SettingId.DOCK_RESET,
                title = SettingId.DOCK_RESET.title(isZh),
                subtitle = if (isZh) "将替换当前 Dock 的布局和外观。" else "Replaces your current Dock layout and appearance.",
                actionLabel = if (isZh) "恢复默认…" else "Reset…",
                accent = OpalPalette.AccentAmber,
                onClick = { confirmReset = true },
            )
        } else {
            OpalText(
                text = if (isZh) "确定用默认设置替换当前 Dock 配置？" else "Replace the current Dock configuration with its defaults?",
                color = OpalPalette.TextSecondary,
                fontSize = 13.sp,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OpalButton(
                    label = stringResource(android.R.string.cancel),
                    filled = false, compact = true, modifier = Modifier.weight(1f),
                    onClick = { confirmReset = false },
                )
                OpalButton(
                    label = if (isZh) "恢复默认" else "Reset Dock",
                    accent = OpalPalette.AccentAmber, compact = true, modifier = Modifier.weight(1f),
                    onClick = {
                        confirmReset = false
                        DockCustomizationStore.reset(ctx)
                        AppPrefs.resetDockAppearance(ctx)
                        io.github.lengsukq.opaldesk.bar.BarLayoutStore.reset(ctx, io.github.lengsukq.opaldesk.bar.BarKind.DOCK)
                        Toast.makeText(ctx, if (isZh) "已恢复默认 Dock 配置" else "Dock settings reset to defaults", Toast.LENGTH_SHORT).show()
                    },
                )
            }
        }
    }
}

@Composable
internal fun DexDisplayCastSettingsSection(bridge: BridgeClient, isZh: Boolean) {
    val ctx = LocalContext.current
    val status by bridge.statusFlow.collectAsState()
    val remoteStatus by bridge.remoteStatusFlow.collectAsState()
    val profileState by ProfileConfigStore.stateFlow.collectAsState()
    val activeSlot = profileState.activeSavedSlot
    val isLocalSlot = activeSlot.isLocalOnlySlot
    val projectionMode by AppPrefs.externalProjectionModeFlow.collectAsState()
    val native1To1 = !isLocalSlot && activeSlot.externalNative1To1
    val autoCustomRes = !isLocalSlot && activeSlot.autoCustomResolutionEnabled
    val slotCustomRes = activeSlot.effectiveCustomResolution
    val autoBlackout by AppPrefs.autoBlackoutOnCastFlow.collectAsState()
    val autoTrackpad by AppPrefs.autoShowPhoneTrackpadFlow.collectAsState()
    val autoEnterDex by AppPrefs.autoEnterDexFlow.collectAsState()
    val castBitrateKbps by AppPrefs.castBitrateKbpsFlow.collectAsState()

    val curFps = if (status.connected) status.targetFps else profileState.workingConfig.targetFps
    val curDpiPct = if (status.connected) status.windowDpiScalePct else profileState.workingConfig.windowDpiScalePct
    val curGlobalDpi = if (status.connected) status.globalCustomDpi else profileState.workingConfig.globalCustomDpi

    DesktopScaleSettings(isZh)
    // 1. Clarity, DPI & Frame Rate
    DexSettingsGroupCard(
        settingId = SettingId.DISPLAY,
        title = SettingId.DISPLAY.title(isZh),
        subtitle = when {
            !status.connected -> if (isZh) "引擎未连接，帧率和窗口缩放将保存在本机。" else "Engine offline. Frame rate and window scale are saved locally."
            isZh -> "当前槽位 ${activeSlot.id + 1} · ${activeSlot.name} · 窗口缩放 $curDpiPct%"
            else -> "Slot ${activeSlot.id + 1} · ${activeSlot.name} · Window scale $curDpiPct%"
        },
    ) {
        OpalText(text = SettingId.FPS.title(isZh), modifier = Modifier.settingSearchHighlight(SettingId.FPS), fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        val fpsValues = io.github.lengsukq.opaldesk.ui.displayFrameRates
        val fpsIdx = fpsValues.indexOf(curFps).let { if (it >= 0) it else 0 }
        OpalSegmentedRow(
            options = fpsValues.map { if (it == 0) (if (isZh) "自动" else "Auto") else "${it}Hz" },
            selectedIndex = fpsIdx,
            onSelect = { idx -> bridge.updateDisplayPrefsAsync(fpsValues[idx], curDpiPct, status.windowSupersampleMode) },
        )

        OpalText(text = SettingId.WINDOW_DPI.title(isZh), modifier = Modifier.settingSearchHighlight(SettingId.WINDOW_DPI), fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        io.github.lengsukq.opaldesk.ui.OpalNumericControl(
            value = curDpiPct.toFloat(),
            range = io.github.lengsukq.opaldesk.input.DisplayTuningBounds.MIN_DPI_SCALE_PERCENT.toFloat()..
                io.github.lengsukq.opaldesk.input.DisplayTuningBounds.MAX_DPI_SCALE_PERCENT.toFloat(),
            defaultValue = 100f, suffix = "%", step = 1f,
            onCommit = { bridge.updateDisplayPrefsAsync(curFps, it.roundToInt(), status.windowSupersampleMode) },
        )

        OpalText(text = SettingId.CUSTOM_DPI.title(isZh), modifier = Modifier.settingSearchHighlight(SettingId.CUSTOM_DPI), fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        OpalSegmentedRow(
            options = if (isZh) listOf("自动", "自定义") else listOf("Auto", "Custom"),
            selectedIndex = if (curGlobalDpi > 0) 1 else 0,
            onSelect = { idx -> bridge.setGlobalCustomDpiAsync(ctx, if (idx == 0) 0 else curGlobalDpi.takeIf { it > 0 } ?: 240) },
        )
        if (curGlobalDpi > 0) io.github.lengsukq.opaldesk.ui.OpalNumericControl(
            value = curGlobalDpi.toFloat(), range = ProfileConfigStore.MIN_DPI.toFloat()..ProfileConfigStore.MAX_DPI.toFloat(),
            defaultValue = 240f, suffix = " DPI", step = 1f, exactDpi = true,
            onCommit = { bridge.setGlobalCustomDpiAsync(ctx, it.roundToInt()) },
        )

        OpalText(text = SettingId.CLARITY.title(isZh), modifier = Modifier.settingSearchHighlight(SettingId.CLARITY), fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        val ssIdx = status.windowSupersampleMode.coerceIn(BridgeProtocol.WindowSupersample.COMPAT, BridgeProtocol.WindowSupersample.NATIVE_1X)
        OpalSegmentedRow(
            options = if (isZh) listOf("兼容优先", "均衡清晰", "原生 1:1") else listOf("Compat", "Balanced", "Native 1x"),
            selectedIndex = ssIdx,
            onSelect = { idx -> bridge.updateDisplayPrefsAsync(curFps, curDpiPct, idx) },
        )

        DexSettingsDivider()
        OpalSegmentedRow(
            options = if (isZh) listOf("外接屏自动模式", "独立演示模式") else listOf("Auto External", "Presentation"),
            selectedIndex = projectionMode.coerceIn(AppPrefs.PROJECTION_MODE_AUTO, AppPrefs.PROJECTION_MODE_PRESENTATION),
            onSelect = { AppPrefs.setExternalProjectionMode(ctx, it) },
        )
        io.github.lengsukq.opaldesk.ui.WiredStabilityCompatibilitySetting()
        io.github.lengsukq.opaldesk.ui.WiredDisplayRotationOptions()
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.NATIVE_OUTPUT),
            title = SettingId.NATIVE_OUTPUT.title(isZh),
            subtitle = if (isZh) "随槽位 ${activeSlot.id + 1} (${activeSlot.name}) 保存" else "Bound to Slot ${activeSlot.id + 1} (${activeSlot.name})",
            checked = native1To1,
            onCheckedChange = { enabled ->
                if (isLocalSlot) {
                    Toast.makeText(
                        ctx,
                        if (isZh) "槽位 1 固定跟随本机主屏，请先切换至槽位 2–5" else "Slot 1 keeps device native; select Slots 2–5",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    ProfileConfigStore.persistSlotResolutionConfig(
                        ctx = ctx,
                        slotId = activeSlot.id,
                        externalNative1To1 = enabled,
                    )
                }
            },
        )
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.AUTO_RESOLUTION),
            title = SettingId.AUTO_RESOLUTION.title(isZh),
            subtitle = if (isLocalSlot) {
                if (isZh) "本机桌面槽位不可覆写主屏" else "Local slot keeps device native"
            } else {
                if (isZh) "槽位 ${activeSlot.id + 1} · ${slotCustomRes.displayText}" else "Slot ${activeSlot.id + 1} · ${slotCustomRes.displayText}"
            },
            checked = autoCustomRes,
            onCheckedChange = { enabled ->
                if (isLocalSlot) {
                    Toast.makeText(
                        ctx,
                        if (isZh) "槽位 1 固定跟随本机主屏，请先切换至槽位 2–5" else "Slot 1 keeps device native; select Slots 2–5",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    val initSpec = if (enabled && activeSlot.customResolution == null) slotCustomRes else null
                    ProfileConfigStore.persistSlotResolutionConfig(
                        ctx = ctx,
                        slotId = activeSlot.id,
                        customResolution = initSpec,
                        autoCustomResolutionEnabled = enabled,
                    )
                }
            },
        )
    }

    // 2. Wireless Cast & Host Display Automation
    DexSettingsGroupCard(
        settingId = SettingId.WIRELESS,
        title = SettingId.WIRELESS.title(isZh),
    ) {
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.WIFI),
            title = SettingId.WIFI.title(isZh),
            subtitle = if (remoteStatus.wifiEnabled && remoteStatus.lanIp.isNotBlank()) "${remoteStatus.lanIp}:${remoteStatus.wifiPort}" else "",
            checked = remoteStatus.wifiEnabled,
            onCheckedChange = { enabled ->
                bridge.setWifiStreamEnabledAsync(enabled = enabled, port = 19878, bindScope = BridgeProtocol.TlsBindScope.ALL)
            },
        )
        OpalText(
            modifier = Modifier.settingSearchHighlight(SettingId.BITRATE),
            text = SettingId.BITRATE.title(isZh),
            fontSize = 12.5.sp,
            color = OpalPalette.TextSecondary,
        )
        val bitratePresets = AppPrefs.CAST_BITRATE_PRESETS_KBPS.toList()
        val bitrateIdx = bitratePresets.indexOf(castBitrateKbps).let { if (it >= 0) it else 0 }
        OpalSegmentedRow(
            options = bitratePresets.map { AppPrefs.formatCastBitrateLabel(it) },
            selectedIndex = bitrateIdx,
            onSelect = { idx -> AppPrefs.setCastBitrateKbps(ctx, bitratePresets[idx]) },
        )
        CastAudioQualitySetting()
        PeerAv1Setting()
        DexSettingsDivider()
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.BLACKOUT),
            title = SettingId.BLACKOUT.title(isZh),
            subtitle = "",
            checked = autoBlackout,
            onCheckedChange = { AppPrefs.setAutoBlackoutOnCast(ctx, it) },
        )
        CastBlackoutModeSetting()
        if (status.connected) {
            DexSettingsActionRow(
                settingId = SettingId.HOST_SCREEN_POWER,
                title = SettingId.HOST_SCREEN_POWER.title(isZh),
                subtitle = if (status.hostScreenOff) ctx.getString(io.github.lengsukq.opaldesk.hostScreenStateLabel(status)) else "",
                actionLabel = if (status.hostScreenOff) (if (isZh) "点亮" else "Wake") else (if (isZh) "息屏" else "Off"),
                accent = if (status.hostScreenOff) OpalPalette.AccentEmerald else OpalPalette.AccentAmber,
                onClick = { io.github.lengsukq.opaldesk.ui.toggleHostScreenPowerWithToast(ctx, screenOn = status.hostScreenOff) },
            )
        }
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.TRACKPAD_AUTO),
            title = SettingId.TRACKPAD_AUTO.title(isZh),
            subtitle = "",
            checked = autoTrackpad,
            onCheckedChange = { AppPrefs.setAutoShowPhoneTrackpadEnabled(ctx, it) },
        )
        OpalSwitchRow(
            modifier = Modifier.settingSearchHighlight(SettingId.AUTO_DEX),
            title = stringResource(R.string.settings_auto_dex_title),
            subtitle = stringResource(R.string.settings_auto_dex_sub),
            checked = autoEnterDex,
            onCheckedChange = { AppPrefs.setAutoEnterDexEnabled(ctx, it) },
        )
    }
}
