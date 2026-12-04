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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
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
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.update.AppUpdateManager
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
        OpalSwitchRow(
            title = if (isZh) "全部用本机播放" else "Force Phone Speaker",
            subtitle = if (isZh) "便携屏无音响时强制本机发声" else "Play all audio on phone speaker",
            checked = forcePhoneSpeaker,
            onCheckedChange = { enabled ->
                bridge.setForcePhoneSpeakerAsync(ctx, enabled) {
                    Toast.makeText(
                        ctx,
                        if (enabled) {
                            if (isZh) "已开启全部用本机播放" else "Phone speaker playback enabled"
                        } else {
                            if (isZh) "已恢复默认音频输出路由" else "Default audio routing restored"
                        },
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
        )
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
        title = if (isZh) "键鼠与快捷键" else "Pointer & Shortcuts",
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
            OpalText(text = if (isZh) "触控板与指针灵敏度" else "Trackpad & Pointer Speed", fontSize = 13.sp, fontWeight = FontWeight.Medium)
            OpalStatusBadge(label = String.format(Locale.US, "%.2fx", trackpadSensitivity), color = OpalPalette.AccentAmber)
        }
        OpalGlassSlider(
            value = trackpadSensitivity.coerceIn(AppPrefs.MIN_TRACKPAD_SENSITIVITY, AppPrefs.MAX_TRACKPAD_SENSITIVITY),
            valueRange = AppPrefs.MIN_TRACKPAD_SENSITIVITY..AppPrefs.MAX_TRACKPAD_SENSITIVITY,
            onValueChange = { next ->
                AppPrefs.setTrackpadSensitivity(ctx, next)
                bridge.setPointerSpeedAsync(next)
            },
            modifier = Modifier.fillMaxWidth(),
        )
        OpalText(text = if (isZh) "外接鼠标默认目标屏" else "Default Mouse Target", fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        OpalSegmentedRow(
            options = if (isZh) listOf("手机本机屏", "外接 DeX 屏") else listOf("Host Screen", "External DeX"),
            selectedIndex = mouseTarget.coerceIn(AppPrefs.MOUSE_TARGET_LOCAL, AppPrefs.MOUSE_TARGET_EXTERNAL),
            onSelect = { AppPrefs.setMouseTarget(ctx, it) },
        )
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
    isZh: Boolean,
) {
    val ctx = LocalContext.current
    val status by bridge.statusFlow.collectAsState()
    val profileState by ProfileConfigStore.stateFlow.collectAsState()
    val sortByUsage by AppPrefs.sortAppsByUsageFlow.collectAsState()
    val showGuideIcon by AppPrefs.showDesktopGuideIconFlow.collectAsState()
    val swapHeaderButtons by AppPrefs.swapWindowHeaderButtonsFlow.collectAsState()

    val working = profileState.workingConfig
    val effectiveQuota = status.maxVdCount.takeIf { it > 0 } ?: working.maxVdCount

    // 1. Multitasking & Layout Memory
    DexSettingsGroupCard(
        title = if (isZh) "窗口与多任务" else "Windows & Multitasking",
    ) {
        OpalSwitchRow(
            title = if (isZh) "互换窗口左右按钮" else "Swap Window Header Buttons",
            subtitle = "",
            checked = swapHeaderButtons,
            onCheckedChange = { AppPrefs.setSwapWindowHeaderButtons(ctx, it) },
        )
        OpalSwitchRow(
            title = if (isZh) "退出时记住窗口布局" else "Keep Layout on Exit",
            subtitle = "",
            checked = working.keepLayoutOnExit,
            onCheckedChange = { ProfileConfigStore.setWorkingKeepLayoutOnExit(it) },
        )
        OpalSwitchRow(
            title = if (isZh) "启动时自动恢复布局" else "Auto-restore Layout",
            subtitle = "",
            checked = working.autoRestoreLayout,
            onCheckedChange = { ProfileConfigStore.setWorkingAutoRestoreLayout(it) },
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
    val versionName = remember(ctx) { AppUpdateManager.getCurrentVersionName(ctx) }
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

    // 2. Diagnostics, FAQ & Version Info
    DexSettingsGroupCard(
        title = if (isZh) "诊断与关于" else "Diagnostics & About",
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
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                OpalText(text = if (isZh) "OpalDesk 版本信息" else "OpalDesk Version", fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                OpalText(
                    text = if (isZh) "协议版本 v${if (status.protocolVersion > 0) status.protocolVersion else BridgeProtocol.PROTOCOL_VERSION}" else "Protocol v${if (status.protocolVersion > 0) status.protocolVersion else BridgeProtocol.PROTOCOL_VERSION}",
                    fontSize = 11.5.sp,
                    color = OpalPalette.TextSecondary,
                )
            }
            OpalStatusBadge(label = "v$versionName", color = OpalPalette.AccentCyan)
        }
    }
}
