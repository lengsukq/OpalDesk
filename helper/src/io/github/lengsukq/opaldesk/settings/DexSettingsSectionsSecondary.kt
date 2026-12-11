package io.github.lengsukq.opaldesk.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.notifications.OpalNotificationStore
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.ProfileConfigStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.ui.DexImeCatalog
import io.github.lengsukq.opaldesk.ui.DexImeOption
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalGlassSlider
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalSegmentedRow
import io.github.lengsukq.opaldesk.ui.OpalStatusBadge
import io.github.lengsukq.opaldesk.ui.OpalSwitchRow
import io.github.lengsukq.opaldesk.ui.HostAudioPreferenceSelector
import io.github.lengsukq.opaldesk.ui.OpalText
import java.util.Locale

@Composable
internal fun DexAudioSettingsSection(
    bridge: BridgeClient,
    isZh: Boolean,
) {
    val ctx = LocalContext.current
    val status by bridge.statusFlow.collectAsState()
    val forcePhoneSpeaker by AppPrefs.forcePhoneSpeakerFlow.collectAsState()
    val audioRouteMode by AppPrefs.audioRouteModeFlow.collectAsState()
    val remoteMicEnabled by AppPrefs.remoteMicEnabledFlow.collectAsState()
    val remoteCameraEnabled by AppPrefs.remoteCameraEnabledFlow.collectAsState()
    val notifAccessGranted by OpalNotificationStore.accessGrantedFlow.collectAsState()

    val canUseRootCamera = status.connected && status.rootEnhanced
    val effectiveCamera = canUseRootCamera && remoteCameraEnabled

    // 1. Audio Output & Cast Mute Routing
    DexSettingsGroupCard(
        title = if (isZh) "音频输出与投屏" else "Audio Output",
    ) {
        HostAudioPreferenceSelector()
        DexSettingsDivider()
        OpalText(
            text = if (isZh) "投屏音频分流模式" else "Cast Audio Routing Mode",
            fontSize = 12.5.sp,
            color = OpalPalette.TextSecondary,
        )
        OpalSegmentedRow(
            options = if (isZh) listOf("投屏时本机静音", "按应用智能分流") else listOf("Mute Host on Cast", "Split by App"),
            selectedIndex = audioRouteMode.coerceIn(
                BridgeProtocol.AudioRoute.ALL_TO_DEX,
                BridgeProtocol.AudioRoute.SPLIT_BY_APP,
            ),
            onSelect = { mode ->
                bridge.setAudioRouteModeAsync(ctx, mode) {
                    Toast.makeText(
                        ctx,
                        if (mode == BridgeProtocol.AudioRoute.ALL_TO_DEX) {
                            if (isZh) "已切换为投屏时本机静音（全部传至接收端）" else "Host muted during cast (all audio to receiver)"
                        } else {
                            if (isZh) "已切换为按应用智能分流" else "Switched to per-app split audio"
                        },
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
        )
        DexSettingsDivider()
        OpalSwitchRow(
            title = if (isZh) "接收端麦克风回传" else "Remote Microphone",
            subtitle = "",
            checked = remoteMicEnabled,
            onCheckedChange = { enabled ->
                bridge.setRemoteMediaConfigAsync(ctx, enabled, effectiveCamera)
            },
        )
        OpalSwitchRow(
            title = if (isZh) "虚拟摄像头回传" else "Remote Camera",
            subtitle = if (canUseRootCamera) "" else (if (isZh) "需开启 Root 增强" else "Requires Root enhancement"),
            checked = effectiveCamera,
            onCheckedChange = { enabled ->
                if (enabled && !canUseRootCamera) {
                    Toast.makeText(
                        ctx,
                        if (isZh) "需要启用 Root 增强模式才能使用虚拟摄像头" else "Root enhancement required for virtual camera",
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@OpalSwitchRow
                }
                bridge.setRemoteMediaConfigAsync(ctx, remoteMicEnabled, enabled)
            },
        )
    }

    // 2. Media Control & Notification Listener Permission
    DexSettingsGroupCard(
        title = if (isZh) "通知与媒体权限" else "Notification Access",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OpalStatusBadge(
                    label = if (notifAccessGranted) {
                        if (isZh) "通知使用权已授权" else "Notification Access Granted"
                    } else {
                        if (isZh) "未授予通知使用权" else "Notification Access Needed"
                    },
                    color = if (notifAccessGranted) OpalPalette.AccentEmerald else OpalPalette.AccentAmber,
                )
                OpalText(
                    text = if (notifAccessGranted) {
                        if (isZh) "媒体播放控制与跨设备通知同步已正常工作" else "Media session controls and notification sync are active"
                    } else {
                        if (isZh) "点击右侧按钮前往系统设置勾选 OpalDesk" else "Tap to grant Notification Access for OpalDesk in system settings"
                    },
                    fontSize = 11.5.sp,
                    color = OpalPalette.TextSecondary,
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.End,
            ) {
                OpalButton(
                    label = if (notifAccessGranted) (if (isZh) "管理权限" else "Manage") else (if (isZh) "一键授权" else "Grant Now"),
                    compact = true,
                    filled = !notifAccessGranted,
                    accent = if (notifAccessGranted) OpalPalette.AccentEmerald else OpalPalette.AccentBlue,
                    onClick = { OpalNotificationStore.openNotificationAccessSettings(ctx) },
                )
                OpalButton(
                    label = if (isZh) "刷新状态" else "Refresh",
                    compact = true,
                    filled = false,
                    accent = OpalPalette.AccentCyan,
                    onClick = { OpalNotificationStore.refreshAccessState(ctx) },
                )
            }
        }
    }
    val desktopTheme by androidx.compose.runtime.remember(ctx) { io.github.lengsukq.opaldesk.prefs.DesktopThemePrefs.observe(ctx) }.collectAsState()
    DexSettingsGroupCard(title = if (isZh) "桌面触控手势" else "Desktop touch gestures",
        subtitle = if (isZh) "仅在桌面空白区域生效，不拦截应用内手势" else "Works on empty desktop space without intercepting app gestures") {
        OpalSwitchRow(title = if (isZh) "启用多指手势" else "Enable multi-touch gestures",
            subtitle = if (isZh) "三指上滑：调度中心 · 左右滑：切换任务组 · 捏合：显示桌面" else "Three fingers: up for overview, sideways for stages, pinch for desktop",
            checked = desktopTheme.desktopGestures,
            onCheckedChange = { enabled -> io.github.lengsukq.opaldesk.prefs.DesktopThemePrefs.update(ctx) { it.copy(desktopGestures = enabled) } })
    }
}

@Composable
internal fun DexInputImeSettingsSection(
    bridge: BridgeClient,
    isZh: Boolean,
    onOpenKeyBindings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val imeState by bridge.imeStateFlow.collectAsState()
    val inputBindings by bridge.inputBindingsFlow.collectAsState()
    val dexImeDisplayMode by AppPrefs.dexImeDisplayModeFlow.collectAsState()
    val lockedImeId by AppPrefs.dexLockedImeIdFlow.collectAsState()
    val muteHostOnCast by AppPrefs.muteHostImeOnCastFlow.collectAsState()
    val hardKbdMode by AppPrefs.hardKbdSoftImeModeFlow.collectAsState()
    val autoBridgeOnCast by AppPrefs.autoBridgeImeOnCastFlow.collectAsState()
    val trackpadSensitivity by AppPrefs.trackpadSensitivityFlow.collectAsState()
    val mouseTarget by AppPrefs.mouseTargetFlow.collectAsState()
    val globalShortcuts by AppPrefs.globalShortcutsEnabledFlow.collectAsState()

    var localImes by remember { mutableStateOf<List<DexImeOption>>(emptyList()) }
    LaunchedEffect(Unit) {
        localImes = DexImeCatalog.loadLocalEnabledImes(ctx)
        bridge.refreshDexImeStateAsync()
    }
    val imeOptions = remember(localImes, imeState.enabledImeIds, lockedImeId, imeState.currentImeId) {
        DexImeCatalog.mergeOptions(
            localOptions = localImes,
            daemonEnabledIds = imeState.enabledImeIds,
            lockedImeId = lockedImeId,
            currentSystemImeId = imeState.currentImeId,
        )
    }

    // 1. Converged Input Method (Display Location + Auto/Locked System IME)
    DexSettingsGroupCard(
        title = if (isZh) "输入法" else "Input Method",
    ) {
        OpalText(
            text = if (isZh) "输入法显示位置" else "Keyboard Display Location",
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = OpalPalette.TextPrimary,
        )
        OpalSegmentedRow(
            options = if (isZh) {
                listOf(
                    DexImeCatalog.displayModeTitle(BridgeProtocol.DexImeDisplayMode.AUTO),
                    DexImeCatalog.displayModeTitle(BridgeProtocol.DexImeDisplayMode.ALWAYS_LOCAL),
                    DexImeCatalog.displayModeTitle(BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST),
                )
            } else {
                listOf("Auto", "In Window", "Phone Screen")
            },
            selectedIndex = dexImeDisplayMode.coerceIn(
                BridgeProtocol.DexImeDisplayMode.AUTO,
                BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST,
            ),
            onSelect = { nextMode ->
                bridge.setDexImeConfigAsync(
                    ctx = ctx,
                    displayMode = nextMode,
                    lockedImeId = lockedImeId,
                    muteHostOnCast = muteHostOnCast,
                    showWithHardKbd = hardKbdMode,
                    autoBridgeImeOnCast = autoBridgeOnCast,
                )
            },
        )
        OpalText(
            text = if (isZh) {
                DexImeCatalog.displayModeDescription(dexImeDisplayMode)
            } else {
                when (dexImeDisplayMode) {
                    BridgeProtocol.DexImeDisplayMode.ALWAYS_LOCAL ->
                        "Always render the system IME natively inside app windows on local DeX and external displays"
                    BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST ->
                        "Always route soft keyboards back to the phone screen (ideal for phone trackpad typing)"
                    else ->
                        "Auto: native in-window IME on external displays & physical keyboards, full-width phone IME on local touch, receiver IME on cast"
                }
            },
            fontSize = 11.5.sp,
            color = OpalPalette.TextSecondary,
        )
        DexSettingsDivider()
        val displayChoices = listOf("" to (if (isZh) "自动（推荐）" else "Auto")) +
            imeOptions.take(3).map { it.id to it.label }
        val selectedImeIdx = displayChoices.indexOfFirst { it.first == lockedImeId }.let { if (it >= 0) it else 0 }
        OpalSegmentedRow(
            options = displayChoices.map { it.second.take(8) },
            selectedIndex = selectedImeIdx,
            onSelect = { idx ->
                bridge.setDexImeConfigAsync(
                    ctx = ctx,
                    displayMode = dexImeDisplayMode,
                    lockedImeId = displayChoices[idx].first,
                    muteHostOnCast = muteHostOnCast,
                    showWithHardKbd = hardKbdMode,
                    autoBridgeImeOnCast = autoBridgeOnCast,
                )
            },
        )
    }

    // 2. Key Bindings, Pointer & Trackpad
    DexSettingsGroupCard(
        title = if (isZh) "外接设备与快捷键" else "External Input & Shortcuts",
    ) {
        DexSettingsActionRow(
            title = if (isZh) "键鼠映射" else "Key & Mouse Bindings",
            subtitle = if (isZh) "${inputBindings.size} 条规则" else "${inputBindings.size} rules",
            actionLabel = if (isZh) "编辑" else "Edit",
            filled = true,
            onClick = {
                onDismiss()
                onOpenKeyBindings()
            },
        )
        DexSettingsDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(text = if (isZh) "虚拟触控板灵敏度" else "Virtual Trackpad Speed", fontSize = 13.sp, fontWeight = FontWeight.Medium)
            OpalStatusBadge(label = String.format(Locale.US, "%.2fx", trackpadSensitivity), color = OpalPalette.AccentAmber)
        }
        io.github.lengsukq.opaldesk.ui.OpalNumericControl(
            value = trackpadSensitivity, range = AppPrefs.MIN_TRACKPAD_SENSITIVITY..AppPrefs.MAX_TRACKPAD_SENSITIVITY,
            defaultValue = AppPrefs.DEFAULT_TRACKPAD_SENSITIVITY, suffix = "×", decimals = 2,
            onCommit = { AppPrefs.setTrackpadSensitivity(ctx, it) },
        )
        DexSettingsDivider()
        io.github.lengsukq.opaldesk.ui.MousePointerSettings()
        DexSettingsDivider()
        OpalText(text = if (isZh) "外接鼠标默认目标屏" else "Default Mouse Target", fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        OpalSegmentedRow(
            options = if (isZh) listOf("手机本机屏", "外接 DeX 屏") else listOf("Host Screen", "External DeX"),
            selectedIndex = mouseTarget.coerceIn(AppPrefs.MOUSE_TARGET_LOCAL, AppPrefs.MOUSE_TARGET_EXTERNAL),
            onSelect = { AppPrefs.setMouseTarget(ctx, it) },
        )
        val betaPeripheral by io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.state.collectAsState()
        val daemonStatus by bridge.statusFlow.collectAsState()
        LaunchedEffect(daemonStatus.connected, betaPeripheral.enabled, betaPeripheral.transitioning, betaPeripheral.recovery) {
            if (daemonStatus.connected) {
                io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.refreshStatus()
                while (betaPeripheral.enabled || betaPeripheral.transitioning > 0 || betaPeripheral.recovery > 0) {
                    kotlinx.coroutines.delay(1500L)
                    io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.refreshStatus()
                }
            }
        }
        OpalSwitchRow(
            title = if (isZh) "原生外设路由（Beta）" else "Native Peripheral Routing (Beta)",
            subtitle = when {
                betaPeripheral.recovery > 0 -> if (isZh) "存在未确认恢复的外设关联，请重启引擎或重新开关实验功能" else "Unverified restoration; restart the engine or retry the experiment."
                betaPeripheral.failed -> if (isZh) "系统未能完成绑定或恢复，请检查系统支持或重启引擎" else "Binding or restoration failed. Check system support or restart the engine."
                betaPeripheral.transitioning > 0 -> if (isZh) "正在切换或解除关联 · 已验证 ${betaPeripheral.bound} 个" else "Changing associations · ${betaPeripheral.bound} verified"
                betaPeripheral.enabled -> if (isZh) "已验证锁定 ${betaPeripheral.bound} 个 · 失败或待重试 ${betaPeripheral.unsupported} 个" else "${betaPeripheral.bound} verified · ${betaPeripheral.unsupported} failed or retrying"
                else -> if (isZh) "由系统识别外设并尝试原生绑定；退出 DeX 时解除关联，重启引擎后默认关闭"
                    else "Let Android identify peripherals and try native associations. Released on DeX exit; off after restart."
            },
            checked = betaPeripheral.enabled,
            enabled = daemonStatus.connected && !betaPeripheral.pending,
            onCheckedChange = { io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.setEnabled(it) },
        )
        if (betaPeripheral.enabled) {
            val targets = if (isZh) listOf("本机 / 系统默认", "外接桌面") else listOf("Host / System", "External")
            OpalText(text = if (isZh) "数位笔目标屏" else "Pen Target", fontSize = 12.5.sp)
            OpalSegmentedRow(options = targets, selectedIndex = if (betaPeripheral.penExternal) 1 else 0,
                onSelect = { if (!betaPeripheral.pending) io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.setRouting(it == 1, betaPeripheral.touchExternal) })
            OpalText(text = if (isZh) "触控屏目标屏" else "Touchscreen Target", fontSize = 12.5.sp)
            OpalSegmentedRow(options = targets, selectedIndex = if (betaPeripheral.touchExternal) 1 else 0,
                onSelect = { if (!betaPeripheral.pending) io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.setRouting(betaPeripheral.penExternal, it == 1) })
            OpalText(text = if (isZh) "键盘沿用原有路由，手柄跟随焦点；同一复合 HID 接口无法拆分，优先使用数位笔目标屏。"
                else "Keyboard routing is unchanged; gamepads follow focus. A composite HID interface uses one target, prioritizing the pen.", fontSize = 11.5.sp, color = OpalPalette.TextSecondary)
        }
        val navigationPrefs by remember(ctx) { io.github.lengsukq.opaldesk.prefs.DesktopThemePrefs.observe(ctx) }.collectAsState()
        OpalSwitchRow(
            title = if (isZh) "外接屏导航手势（Beta）" else "External Navigation Gestures (Beta)",
            subtitle = if (isZh) "默认关闭。左右边缘内滑返回，底部上滑回桌面，上滑停留打开任务总览，底部横滑切换窗口。"
                else "Off by default. Swipe in to go back, up for desktop, hold for overview, sideways to switch windows.",
            checked = navigationPrefs.externalNavigationGestures,
            onCheckedChange = { enabled -> io.github.lengsukq.opaldesk.prefs.DesktopThemePrefs.update(ctx) { it.copy(externalNavigationGestures = enabled) } },
        )
        if (navigationPrefs.externalNavigationGestures) {
            var edgeDraft by remember { mutableStateOf<Float?>(null) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OpalText(text = if (isZh) "边缘触发宽度" else "Edge Gesture Width", fontSize = 12.5.sp)
                Spacer(Modifier.weight(1f))
                OpalText(text = "${(edgeDraft ?: navigationPrefs.externalNavigationEdgeDp.toFloat()).toInt()} dp",
                    fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
            }
            OpalGlassSlider(
                value = navigationPrefs.externalNavigationEdgeDp.toFloat(),
                valueRange = 4f..24f,
                onDraft = { edgeDraft = it },
                onCommit = { width -> io.github.lengsukq.opaldesk.prefs.DesktopThemePrefs.update(ctx) {
                    it.copy(externalNavigationEdgeDp = kotlin.math.round(width).toInt())
                } },
                modifier = Modifier.fillMaxWidth(),
            )
            OpalText(text = if (isZh) "宽度越小，留白越少，但更难从边缘触发。默认 8 dp；顶部不额外留白。"
                else "Narrower rails save space but are harder to trigger. Default 8 dp; no extra top margin.",
                fontSize = 11.5.sp, color = OpalPalette.TextSecondary)
            OpalButton(label = if (isZh) "恢复默认宽度" else "Reset Width", compact = true, filled = false,
                onClick = { io.github.lengsukq.opaldesk.prefs.DesktopThemePrefs.update(ctx) { it.copy(externalNavigationEdgeDp = 8) } })
            OpalSwitchRow(
                title = if (isZh) "四指下滑退出全屏" else "Four-finger Swipe Down to Exit Fullscreen",
                subtitle = if (isZh) "仅在全屏窗口内生效，恢复原窗口，不关闭应用。可能与应用自己的四指手势冲突，默认关闭。"
                    else "Only in fullscreen; restores the window without closing the app. May conflict with app four-finger gestures. Off by default.",
                checked = navigationPrefs.externalFourFingerExit,
                onCheckedChange = { enabled -> io.github.lengsukq.opaldesk.prefs.DesktopThemePrefs.update(ctx) { it.copy(externalFourFingerExit = enabled) } },
            )
        }
        var showInputDiagnostics by remember { mutableStateOf(false) }
        DexSettingsActionRow(
            title = if (isZh) "外接设备诊断" else "Peripheral Diagnostics",
            subtitle = if (isZh) "设备 · ID · 系统输入源 · 关联显示器 · 绑定状态" else "Device · ID · Android source · Display · Binding state",
            actionLabel = if (showInputDiagnostics) (if (isZh) "收起" else "Hide") else (if (isZh) "查看" else "View"),
            filled = false,
            onClick = {
                showInputDiagnostics = !showInputDiagnostics
                if (showInputDiagnostics) io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.refreshStatus(includeDiagnostics = true)
            },
        )
        if (showInputDiagnostics) {
            LaunchedEffect(daemonStatus.connected) {
                while (daemonStatus.connected) {
                    io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.refreshStatus(includeDiagnostics = true)
                    kotlinx.coroutines.delay(2000L)
                }
            }
            OpalText(text = betaPeripheral.diagnostics.trim().ifEmpty {
                if (isZh) "暂无可读取的外接设备" else "No readable external peripherals"
            }, fontSize = 11.5.sp, color = OpalPalette.TextSecondary)
            OpalText(text = if (isZh) "若外接屏被其他显示引擎遮挡，请先关闭其他引擎，再重新扫描外接显示器。"
                else "If another display engine covers the external screen, stop it before rescanning.", fontSize = 11.5.sp, color = OpalPalette.TextSecondary)
            DexSettingsActionRow(
                title = if (isZh) "重新扫描外接屏" else "Rescan External Display",
                subtitle = if (isZh) "不抢占其他应用渲染层" else "Does not seize other apps' render layers",
                actionLabel = if (isZh) "扫描" else "Rescan",
                filled = false,
                onClick = { io.github.lengsukq.opaldesk.BridgeService.requestExternalDisplayRescan(0L) },
            )
        }
        OpalSwitchRow(
            title = if (isZh) "全局快捷键" else "Global Shortcuts",
            subtitle = "",
            checked = globalShortcuts,
            onCheckedChange = { AppPrefs.setGlobalShortcutsEnabled(ctx, it) },
        )
    }
}

@Composable
internal fun DexWindowsSettingsSection(
    bridge: BridgeClient,
    uiState: io.github.lengsukq.opaldesk.compositor.WorkspaceUiState,
    isZh: Boolean,
) {
    val ctx = LocalContext.current
    val status by bridge.statusFlow.collectAsState()
    val profileState by ProfileConfigStore.stateFlow.collectAsState()
    val sortByUsage by AppPrefs.sortAppsByUsageFlow.collectAsState()
    val showGuideIcon by AppPrefs.showDesktopGuideIconFlow.collectAsState()
    val showDexSettingsIcon by AppPrefs.showDesktopDexSettingsIconFlow.collectAsState()
    val swapHeaderButtons by AppPrefs.swapWindowHeaderButtonsFlow.collectAsState()

    val working = profileState.workingConfig
    val effectiveQuota = status.maxVdCount.takeIf { it > 0 } ?: working.maxVdCount
    val scene by bridge.sceneFlow.collectAsState()

    // 1. Multitasking & Layout Memory
    DexSettingsGroupCard(
        title = if (isZh) "窗口与多任务" else "Windows & Multitasking",
    ) {
        OpalText(if (isZh) "默认应用窗口尺寸" else "Default App Window Size", fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        OpalSegmentedRow(
            options = if (isZh) listOf("竖屏", "平板", "桌面") else listOf("Portrait", "Tablet", "Desktop"),
            selectedIndex = status.defaultWindowPreset,
            disabledIndices = if (status.connected && !status.restartRequired) emptySet() else setOf(0, 1, 2),
            onSelect = { bridge.updateDefaultWindowPresetAsync(it) },
        )
        OpalText(
            if (isZh) "竖屏 9:16 · 平板 4:3 · 桌面 16:10。仅用于没有窗口记忆的新应用，已记住的位置和大小优先。"
            else "Portrait 9:16 · Tablet 4:3 · Desktop 16:10. Applies to apps without saved bounds; remembered size and position take priority.",
            fontSize = 11.sp, color = OpalPalette.TextSecondary,
        )
        OpalSwitchRow(
            title = if (isZh) "跟随应用方向请求" else "Follow App Orientation",
            subtitle = if (isZh) "应用请求横竖屏时自动调整浮动窗口；手动调整优先，不改变长期窗口记忆。" else "Adapt floating windows to app orientation requests; manual changes take priority and saved bounds stay intact.",
            checked = status.followAppOrientation,
            enabled = status.connected && !status.restartRequired,
            onCheckedChange = { bridge.updateFollowAppOrientationAsync(it) },
        )
        DexSettingsDivider()
        OpalText(
            if (isZh) "窗口记忆：自动保存单个应用的位置、大小和窗口模式。"
            else "Remember App Window: automatically saves each app's position, size and window mode.",
            fontSize = 11.sp, color = OpalPalette.TextSecondary,
        )
        OpalSwitchRow(
            title = if (isZh) "台前调度" else "Stage Manager",
            subtitle = if (isZh) "在桌面侧边切换任务组；也可在控制中心快速开启" else "Switch groups from desktop thumbnails; also available in Control Center",
            checked = uiState.stageRequested,
            enabled = status.connected && !uiState.stage.busy,
            onCheckedChange = { if (status.connected && !uiState.stage.busy) uiState.stageRequested = it },
        )
        val stagePrefs by remember(ctx) { io.github.lengsukq.opaldesk.prefs.StageModePrefs.observe(ctx) }.collectAsState(initial = io.github.lengsukq.opaldesk.prefs.StageModePrefs.current(ctx))
        val bars = io.github.lengsukq.opaldesk.prefs.StageBarVisibility.entries
        OpalText(if (isZh) "台前调度 · 顶部菜单栏" else "Stage Manager · Menu bar", fontSize = 12.sp, color = OpalPalette.TextSecondary)
        OpalSegmentedRow(options = if (isZh) listOf("跟随桌面", "显示", "隐藏") else listOf("Follow", "Show", "Hide"),
            selectedIndex = stagePrefs.top.ordinal.coerceIn(0, 2), onSelect = { i -> io.github.lengsukq.opaldesk.prefs.StageModePrefs.update(ctx) { it.copy(top = bars[i]) } })
        OpalText(if (isZh) "台前调度 · Dock 栏" else "Stage Manager · Dock", fontSize = 12.sp, color = OpalPalette.TextSecondary)
        OpalSegmentedRow(options = if (isZh) listOf("自动隐藏", "始终显示") else listOf("Auto-hide", "Always show"),
            selectedIndex = if (stagePrefs.dock == io.github.lengsukq.opaldesk.prefs.StageBarVisibility.SHOW) 1 else 0,
            onSelect = { i -> io.github.lengsukq.opaldesk.prefs.StageModePrefs.update(ctx) { it.copy(dock = if (i == 1) io.github.lengsukq.opaldesk.prefs.StageBarVisibility.SHOW else io.github.lengsukq.opaldesk.prefs.StageBarVisibility.AUTO_HIDE) } })
        OpalSwitchRow(title = if (isZh) "自动隐藏任务组缩略图" else "Auto-hide recent groups",
            subtitle = if (isZh) "扩大工作区，触碰左侧边缘显示任务组" else "Expand the workspace and reveal groups at the left edge",
            checked = stagePrefs.autoHideRail, onCheckedChange = { enabled -> io.github.lengsukq.opaldesk.prefs.StageModePrefs.update(ctx) { it.copy(autoHideRail = enabled) } })
        DexSettingsDivider()
        OpalSwitchRow(
            title = if (isZh) "互换窗口左右按钮" else "Swap Window Header Buttons",
            subtitle = "",
            checked = swapHeaderButtons,
            onCheckedChange = { AppPrefs.setSwapWindowHeaderButtons(ctx, it) },
        )
        OpalSwitchRow(
            title = if (isZh) "退出时记住窗口布局" else "Keep Layout on Exit",
            subtitle = if (isZh) "保存整套桌面布局；单个应用窗口大小和位置会自动记忆。" else "Save the whole desktop layout; individual app size and position are remembered automatically.",
            checked = working.keepLayoutOnExit,
            onCheckedChange = { ProfileConfigStore.setWorkingKeepLayoutOnExit(it) },
        )
        DexSettingsDivider()
        OpalText(text = if (isZh) "并发活跃窗口配额 (VirtualDisplay)" else "Active Window Pool Quota", fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        val quotaOptions = listOf(4, 6, 8, 10)
        val quotaIdx = quotaOptions.indexOf(effectiveQuota).let { if (it >= 0) it else 1 }
        OpalSegmentedRow(
            options = quotaOptions.map { if (isZh) "$it 窗口" else "$it Wins" },
            selectedIndex = quotaIdx,
            onSelect = { idx ->
                val nextQuota = quotaOptions[idx]
                ProfileConfigStore.setWorkingMaxVdCount(nextQuota)
                bridge.updateCompositorConfigAsync(maxVdCount = nextQuota)
            },
        )
        OpalText(text = if (isZh) "智能资源调度" else "Smart resource management", fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        OpalSegmentedRow(
            options = if (isZh) listOf("自动", "性能优先", "省内存") else listOf("Auto", "Performance", "Memory"),
            selectedIndex = scene.resourceMode,
            onSelect = { mode -> if (status.connected) bridge.updateCompositorConfigAsync(resourceMode = mode) },
        )
        val pressureLabel = if (isZh) listOf("充足", "偏紧", "紧张")[scene.memoryPressure]
            else listOf("Normal", "Elevated", "High")[scene.memoryPressure]
        OpalText(text = if (isZh) "内存 · $pressureLabel    活跃窗口 ${scene.activeVdCount} / ${scene.softVdBudget}（软预算）"
            else "Memory · $pressureLabel    Active ${scene.activeVdCount} / ${scene.softVdBudget} (soft budget)",
            fontSize = 11.sp, color = OpalPalette.TextSecondary)
        val sleeping = scene.windows.count { it.isMinimized && it.displayId <= 0 || it.isHibernated }
        OpalText(if (isZh) "深度休眠 $sleeping · 已回收 ${scene.reclaimedCount} 次 · 配额恢复 ${scene.quotaRecoveryCount} 次"
            else "Sleeping $sleeping · Reclaimed ${scene.reclaimedCount} · Quota recovery ${scene.quotaRecoveryCount}",
            fontSize = 11.sp, color = OpalPalette.TextSecondary)
        if (scene.resourceProtected) OpalText(if (isZh) "重要业务运行中，已暂停额外回收" else "Active media/session protected; extra reclamation paused",
            fontSize = 11.sp, color = OpalPalette.TextSecondary)
        OpalText(text = if (isZh) "仅对长时间最小化的窗口进行额外回收；性能优先关闭软预算。" else "Extra reclamation applies only to long-minimized windows. Performance disables the soft budget.",
            fontSize = 11.sp, color = OpalPalette.TextSecondary)
        val strictSystem = (if (status.connected) status.inputBackendMode else working.inputBackendMode) == BridgeProtocol.InputBackend.SYSTEM
        OpalText(text = if (isZh) "鼠标输入模式" else "Mouse Input Mode", fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        OpalSegmentedRow(
            options = if (isZh) listOf("原生鼠标", "触摸兼容") else listOf("Native Mouse", "Touch Compatibility"),
            selectedIndex = if (!strictSystem && status.mouseTouchCompatibility) 1 else 0,
            disabledIndices = if (status.connected && !status.restartRequired && !strictSystem) emptySet() else setOf(0, 1),
            onSelect = { bridge.updateMouseTouchCompatibilityAsync(it == 1) },
        )
        OpalText(text = if (strictSystem) {
            if (isZh) "系统直通不对真实鼠标启用触摸模拟；切回智能自动可恢复原配置。"
            else "System passthrough disables touch emulation for real mice; Auto restores your preference."
        } else if (isZh) "默认保留真实鼠标按键事件；特殊应用可切换为左键模拟触摸。UHID 保留原有兼容行为。"
            else "Native mouse button events by default; switch to touch emulation for specific apps. UHID keeps its compatibility behavior.",
            fontSize = 11.sp, color = OpalPalette.TextSecondary)
        OpalText(text = if (isZh) "窗口输入注入后端" else "Window Input Backend", fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        val backendIdx = when (if (status.connected) status.inputBackendMode else working.inputBackendMode) {
            BridgeProtocol.InputBackend.SYSTEM -> 1
            BridgeProtocol.InputBackend.UHID -> 2
            else -> 0
        }
        OpalSegmentedRow(
            options = if (isZh) listOf("智能自动", "系统直通", "UHID 虚拟外设") else listOf("Auto", "System", "UHID"),
            selectedIndex = backendIdx,
            onSelect = { idx ->
                val mode = when (idx) {
                    1 -> BridgeProtocol.InputBackend.SYSTEM
                    2 -> BridgeProtocol.InputBackend.UHID
                    else -> BridgeProtocol.InputBackend.AUTO
                }
                ProfileConfigStore.setWorkingInputBackendMode(mode)
                bridge.updateCompositorConfigAsync(inputBackendMode = mode)
            },
        )
        OpalText(text = if (isZh) "系统直通优先保留原生输入事件，不自动回退 UHID；若系统拒绝注入或原生事件不可用，请切回智能自动或 UHID。"
            else "System preserves original input without automatic UHID fallback. If injection is blocked or native events are unavailable, switch to Auto or UHID.",
            fontSize = 11.sp, color = OpalPalette.TextSecondary)
    }

    // 2. App Drawer & Quick Maintenance
    DexSettingsGroupCard(
        title = if (isZh) "桌面与维护" else "Desktop & Maintenance",
    ) {
        OpalSwitchRow(
            title = if (isZh) "按常用频率排序应用" else "Sort Apps by Usage",
            subtitle = "",
            checked = sortByUsage,
            onCheckedChange = { AppPrefs.setSortAppsByUsage(ctx, it) },
        )
        OpalSwitchRow(
            title = if (isZh) "显示桌面使用指南图标" else "Show Guide Icon",
            subtitle = "",
            checked = showGuideIcon,
            onCheckedChange = { AppPrefs.setDesktopGuideIconVisible(ctx, it) },
        )
        OpalSwitchRow(
            title = stringResource(R.string.settings_dex_settings_icon_title),
            subtitle = stringResource(R.string.settings_dex_settings_icon_sub),
            checked = showDexSettingsIcon,
            onCheckedChange = { AppPrefs.setDesktopDexSettingsIconVisible(ctx, it) },
        )
        if (status.connected) {
            DexSettingsDivider()
            DexSettingsActionRow(
                title = if (isZh) "关闭全部窗口" else "Close All Windows",
                subtitle = if (isZh) "${status.windowCount} 个运行中" else "${status.windowCount} open",
                actionLabel = if (isZh) "全部关闭" else "Close All",
                accent = OpalPalette.AccentAmber,
                onClick = { bridge.closeAllWindowsAsync(removeTasks = false) },
            )
        }
    }
}

@Composable
internal fun DexSystemDiagSettingsSection(
    bridge: BridgeClient,
    isZh: Boolean,
    onOpenFaq: () -> Unit,
    onUploadLogs: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val status by bridge.statusFlow.collectAsState()
    var autoShizuku by remember { mutableStateOf(AppPrefs.isAutoShizukuEnabled(ctx)) }
    var autoRoot by remember { mutableStateOf(AppPrefs.isAutoRootEnabled(ctx)) }

    // 1. Shizuku / Daemon Runtime Status
    DexSettingsGroupCard(
        title = if (isZh) "引擎与激活" else "Engine & Activation",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalStatusBadge(
                label = if (status.connected) {
                    if (isZh) "引擎运行中" else "Engine Running"
                } else {
                    if (isZh) "守护进程离线" else "Daemon Offline"
                },
                color = if (status.connected) OpalPalette.AccentEmerald else OpalPalette.AccentAmber,
            )
            OpalButton(
                label = if (isZh) "刷新" else "Refresh",
                compact = true,
                filled = false,
                accent = OpalPalette.AccentCyan,
                onClick = {
                    Thread({
                        bridge.refreshStatus()
                        bridge.refreshRemoteStatus()
                    }, "DexSettingsStatusRefresh").start()
                },
            )
        }
        OpalText(text = status.privilegeSummary, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
        OpalText(
            text = if (status.connected) {
                val base = "${status.canvasWidth}×${status.canvasHeight} · ${status.canvasDpi}dpi · VD ${status.activeVdCount}/${status.maxVdCount}"
                "$base · ${status.injectBackendLabel}"
            } else {
                if (isZh) "请前往控制台激活引擎" else "Activate engine from Console"
            },
            fontSize = 11.5.sp,
            color = OpalPalette.TextSecondary,
        )
        DexSettingsDivider()
        OpalSwitchRow(
            title = if (isZh) "启动时自动通过 Shizuku 激活" else "Auto-activate via Shizuku",
            subtitle = "",
            checked = autoShizuku,
            onCheckedChange = { enabled ->
                autoShizuku = enabled
                AppPrefs.setAutoShizukuEnabled(ctx, enabled)
            },
        )
        OpalSwitchRow(
            title = if (isZh) "启动时自动尝试 Root 激活" else "Auto-activate via Root",
            subtitle = "",
            checked = autoRoot,
            onCheckedChange = { enabled ->
                autoRoot = enabled
                AppPrefs.setAutoRootEnabled(ctx, enabled)
            },
        )
    }

    // Keep the negotiated protocol with engine diagnostics; application details live under About.
    DexSettingsGroupCard(
        title = if (isZh) "诊断与帮助" else "Diagnostics & Help",
    ) {
        DexSettingsActionRow(
            title = if (isZh) "上传诊断日志" else "Upload Logs",
            subtitle = "",
            actionLabel = if (isZh) "上传" else "Upload",
            filled = true,
            accent = OpalPalette.AccentBlue,
            onClick = {
                onDismiss()
                onUploadLogs()
            },
        )
        DexSettingsDivider()
        DexSettingsActionRow(
            title = if (isZh) "常见问题 FAQ" else "FAQ",
            subtitle = "",
            actionLabel = if (isZh) "查看" else "Open",
            accent = OpalPalette.AccentEmerald,
            onClick = {
                onDismiss()
                onOpenFaq()
            },
        )
        DexSettingsDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(text = if (isZh) "协议版本" else "Protocol version", fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            OpalStatusBadge(label = "v${status.protocolVersion.takeIf { it > 0 } ?: BridgeProtocol.PROTOCOL_VERSION}", color = OpalPalette.AccentCyan)
        }
    }
}
