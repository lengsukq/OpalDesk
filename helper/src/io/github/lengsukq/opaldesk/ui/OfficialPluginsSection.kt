package io.github.lengsukq.opaldesk.ui

import android.view.Display
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.OfficialPluginState
import io.github.lengsukq.opaldesk.officialPluginState
import io.github.lengsukq.opaldesk.installOfficialPlugin
import io.github.lengsukq.opaldesk.uninstallOfficialPlugin
import io.github.lengsukq.opaldesk.plugins.OfficialPluginCatalog
import io.github.lengsukq.opaldesk.plugins.OfficialPluginDownloads
import io.github.lengsukq.opaldesk.plugins.OfficialPluginUpdateChecker
import io.github.lengsukq.opaldesk.plugins.OfficialPluginVersion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows official plugins and explicit preview build capabilities. */
@Composable
internal fun OfficialPluginsSection(connected: Boolean, isZh: Boolean, navController: ConsoleNavigationController? = null) {
    val ctx = LocalContext.current
    val onPhone = LocalView.current.display?.displayId == Display.DEFAULT_DISPLAY
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(OfficialPluginState()) }
    val busy by OfficialPluginUpdateChecker.activeOperation.collectAsState()
    val releases by OfficialPluginUpdateChecker.releaseFlow.collectAsState()
    var operationJob by remember { mutableStateOf<Job?>(null) }
    var installing by remember { mutableStateOf(false) }
    val remote by BridgeClient.remoteStatusFlow.collectAsState()
    var progress by remember { mutableStateOf<Int?>(null) }
    var message by remember { mutableStateOf("") }
    val plugins = OfficialPluginCatalog.entries
    var expanded by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var checkRequest by remember { mutableIntStateOf(0) }
    LaunchedEffect(connected, state.supported, state.ipv6Supported, checkRequest) {
        if (!connected || (!state.supported && !state.ipv6Supported)) return@LaunchedEffect
        var manual = checkRequest > 0
        while (true) {
            checking = true
            try {
                plugins.filter { it.supported(state) }.forEach { OfficialPluginUpdateChecker.check(ctx, it.id, force = manual) }
            } finally { checking = false }
            manual = false
            val failed = plugins.filter { it.supported(state) }.any { OfficialPluginUpdateChecker.releaseFlow.value[it.id]?.version == OfficialPluginVersion.UNKNOWN }
            kotlinx.coroutines.delay(if (failed) 60_000L else 6 * 60 * 60 * 1000L)
        }
    }
    LaunchedEffect(connected) {
        if (!connected) { state = OfficialPluginState(); return@LaunchedEffect }
        while (true) {
            val latest = withContext(Dispatchers.IO) { BridgeClient.officialPluginState() }
            if (busy == null) state = latest
            kotlinx.coroutines.delay(3000)
        }
    }

    fun operation(id: String, remove: Boolean) {
        val descriptor = OfficialPluginCatalog.find(id) ?: return
        if (busy != null || !connected || !onPhone || !descriptor.supported(state) ||
            (if (remove) descriptor.removalBlocked(state) else descriptor.updateBlocked(state, remote))) return
        val header = if (remove) null else releases[id]?.header() ?: return
        if (!OfficialPluginUpdateChecker.tryBeginOperation(id)) return
        progress = null
        message = ""
        installing = remove
        operationJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (remove) BridgeClient.uninstallOfficialPlugin(id)
                    else {
                        val file = OfficialPluginDownloads.download(ctx, id) { progress = it }
                        try {
                            currentCoroutineContext().ensureActive()
                            installing = true
                            BridgeClient.installOfficialPlugin(id, file, requireNotNull(header))
                        }
                        finally { file.delete() }
                    }
                }
                message = when (result) {
                    "" -> if (isZh) "操作完成" else "Completed"
                    "restart_required" -> if (isZh) "请先重启引擎" else "Restart the engine first"
                    "disable_required" -> if (isZh) "请先关闭公网远程控制" else "Disable public remote access first"
                    "release_changed" -> if (isZh) "发布版本已变化，请重新检查更新" else "Release changed; check for updates again"
                    else -> if (isZh) "插件验证或安装失败" else "Plugin verification or installation failed"
                }
                if (result == "release_changed") checkRequest++
            } catch (e: CancellationException) {
                message = if (isZh) "下载已取消" else "Download cancelled"
                throw e
            }
            catch (e: Exception) {
                message = if (e.message == "not_published") {
                    if (isZh) "官方插件尚未发布" else "Official plugin has not been published"
                } else if (isZh) "下载失败，请检查网络" else "Download failed; check the network"
            } finally {
                OfficialPluginUpdateChecker.endOperation()
                progress = null
                installing = false
            }
            state = withContext(Dispatchers.IO) {
                BridgeClient.refreshRemoteStatus()
                BridgeClient.officialPluginState()
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().consoleSearchAnchor(navController, ConsoleSectionKeys.PLUGINS),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val updateCount = plugins.count { it.supported(state) && OfficialPluginVersion.hasUpdate(it.version(state), releases[it.id]?.version ?: -1) }
        val isDark = OpalPalette.isDark

        // Header Frosted Glass Card
        MacGlassSectionCard(
            modifier = Modifier.fillMaxWidth(),
            accentBorder = if (updateCount > 0) OpalPalette.AccentBlue else null,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        OpalText(
                            text = if (isZh) "官方插件中心" else "Official plugins",
                            fontSize = 16.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        )
                        if (updateCount > 0) {
                            PluginStatusPill(
                                text = if (isZh) "$updateCount 项可更新" else "$updateCount updates",
                                tone = OpalPalette.AccentBlue,
                            )
                        }
                    }
                    OpalText(
                        text = if (isZh) "按需扩展公网穿透、串流增强与诊断能力" else "Extend streaming, public access & diagnostics on demand",
                        fontSize = 12.sp,
                        color = OpalPalette.TextSecondary,
                    )
                }
                OpalButton(
                    label = if (checking) { if (isZh) "检查中…" else "Checking…" }
                    else if (isZh) "检查更新" else "Check updates",
                    compact = true,
                    filled = updateCount > 0,
                    enabled = connected && plugins.any { it.supported(state) } && !checking && busy == null,
                    onClick = { checkRequest++ },
                )
            }
        }

        if (!connected || !onPhone) {
            MacGlassSectionCard(
                modifier = Modifier.fillMaxWidth(),
                accentBorder = OpalPalette.AccentAmber.copy(alpha = 0.45f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!connected) {
                        OpalText(
                            text = if (isZh) "连接主机引擎后即可管理插件。" else "Connect the host engine to manage plugins.",
                            fontSize = 12.5.sp,
                            color = OpalPalette.TextPrimary,
                        )
                    }
                    if (!onPhone) {
                        OpalText(
                            text = if (isZh) "请在手机主屏安装、更新或卸载插件。" else "Install, update or uninstall plugins on the phone.",
                            fontSize = 12.5.sp,
                            color = OpalPalette.TextSecondary,
                        )
                    }
                }
            }
        }

        plugins.forEach { plugin ->
            key(plugin.id) {
                val version = plugin.version(state)
                val bundled = plugin.bundled(state)
                val supported = plugin.supported(state)
                val latest = releases[plugin.id]?.version ?: OfficialPluginVersion.UNKNOWN
                val hasUpdate = OfficialPluginVersion.hasUpdate(version, latest)
                val note = when {
                    plugin.id == "moonlight" && state.restartRequired ->
                        if (isZh) "原生库已加载，更新或卸载前请重启引擎。" else "Restart the engine before updating or removing the loaded library."
                    plugin.id == "ipv6" && remote.isPublicIpv6Enabled ->
                        if (isZh) "更新前请关闭公网访问；卸载只断开公网连接。" else "Disable public access before updating; uninstall disconnects public peers only."
                    !supported && !bundled && connected && state.ipv6Bundled ->
                        if (isZh) "当前为预览构建，未配置官方插件通道。请安装正式构建。" else "Preview build without the official plugin channel. Install an official build."
                    !supported && !bundled && connected && plugin.id == "moonlight" && state.ipv6Supported ->
                        if (isZh) "Moonlight 插件仅支持 arm64-v8a 设备。" else "Moonlight requires an arm64-v8a device."
                    !supported && !bundled && connected ->
                        if (isZh) "当前构建或设备暂不支持此插件。" else "This build or device does not support this plugin."
                    else -> ""
                }
                MacGlassSectionCard(
                    modifier = Modifier.fillMaxWidth(),
                    accentBorder = when {
                        version == -2L -> OpalPalette.AccentDanger
                        hasUpdate -> OpalPalette.AccentBlue
                        else -> null
                    },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OfficialPluginRow(
                            plugin.title(isZh), version, latest, plugin.description(isZh), note, isZh,
                            connected && onPhone && busy == null && supported && !plugin.updateBlocked(state, remote),
                            connected && onPhone && busy == null && supported && !plugin.removalBlocked(state),
                            { operation(plugin.id, false) }, { confirmRemove = plugin.id },
                            bundled = bundled, supported = supported,
                        )
                        if (connected && (version > 0 || bundled)) {
                            OpalButton(
                                label = if (expanded == plugin.id) {
                                    if (isZh) "收起配置" else "Hide settings"
                                } else if (isZh) "插件设置" else "Plugin settings",
                                compact = true,
                                filled = false,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { expanded = if (expanded == plugin.id) null else plugin.id },
                            )
                            if (expanded == plugin.id) {
                                RegisteredPluginSettings(plugin.id, version, bundled, connected, isZh)
                            }
                        }
                        if (confirmRemove == plugin.id && connected && supported && (version > 0 || version == -2L)) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(OpalShapes.control)
                                    .background(OpalPalette.AccentDanger.copy(alpha = if (isDark) 0.14f else 0.08f))
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OpalText(
                                    text = if (plugin.id == "ipv6" && remote.isPublicIpv6Enabled) {
                                        if (isZh) "卸载将断开公网连接，局域网投屏不受影响。" else "Uninstall disconnects public peers; LAN sharing stays available."
                                    } else if (isZh) "确定卸载此插件？" else "Uninstall this plugin?",
                                    fontSize = 12.5.sp,
                                    color = OpalPalette.TextPrimary,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OpalButton(
                                        label = if (isZh) "取消" else "Cancel",
                                        compact = true,
                                        filled = false,
                                        onClick = { confirmRemove = null },
                                    )
                                    OpalButton(
                                        label = if (isZh) "确认卸载" else "Confirm uninstall",
                                        compact = true,
                                        enabled = busy == null && onPhone && !plugin.removalBlocked(state),
                                        onClick = { confirmRemove = null; expanded = null; operation(plugin.id, true) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (busy != null) {
            MacGlassSectionCard(
                modifier = Modifier.fillMaxWidth(),
                accentBorder = OpalPalette.AccentBlue.copy(alpha = 0.5f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    OpalText(
                        text = progress?.let { if (isZh) "正在下载… $it%" else "Downloading… $it%" }
                            ?: if (isZh) "正在处理…" else "Working…",
                        fontSize = 12.5.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                    )
                    if (!installing && operationJob?.isActive == true) {
                        OpalButton(
                            label = if (isZh) "取消下载" else "Cancel download",
                            compact = true,
                            filled = false,
                            onClick = { operationJob?.cancel() },
                        )
                    }
                }
            }
        }
        if (message.isNotBlank()) {
            MacGlassSectionCard(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            ) {
                OpalText(text = message, fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
            }
        }
    }
}

@Composable
private fun PluginStatusPill(text: String, tone: androidx.compose.ui.graphics.Color) {
    val isDark = OpalPalette.isDark
    androidx.compose.foundation.layout.Box(
        modifier = Modifier
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(tone.copy(alpha = if (isDark) 0.18f else 0.11f))
            .padding(horizontal = 9.dp, vertical = 3.5.dp),
    ) {
        OpalText(
            text = text,
            fontSize = 11.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            color = tone,
            maxLines = 1,
        )
    }
}

@Composable
private fun OfficialPluginRow(title: String, version: Long, latest: Long, description: String, note: String,
    isZh: Boolean, canInstall: Boolean, canRemove: Boolean, install: () -> Unit, remove: () -> Unit,
    bundled: Boolean, supported: Boolean) {
    val update = OfficialPluginVersion.hasUpdate(version, latest)
    val statusBadge: Pair<String, androidx.compose.ui.graphics.Color> = when {
        bundled -> (if (isZh) "内置预览" else "Bundled") to OpalPalette.AccentCyan
        version == -2L -> (if (isZh) "需修复" else "Repair") to OpalPalette.AccentDanger
        version == -3L -> (if (isZh) "存储不可用" else "Unavailable") to OpalPalette.AccentAmber
        version > 0 -> (if (isZh) "已安装 ${OfficialPluginVersion.name(version)}" else "v${OfficialPluginVersion.name(version)}") to OpalPalette.AccentEmerald
        else -> (if (isZh) "未安装" else "Not installed") to OpalPalette.TextMuted
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            OpalText(
                text = title,
                fontSize = 15.5.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PluginStatusPill(text = statusBadge.first, tone = statusBadge.second)
                if (update && supported && !bundled) {
                    PluginStatusPill(
                        text = if (isZh) "有新版" else "Update",
                        tone = OpalPalette.AccentBlue,
                    )
                }
            }
        }
        OpalText(text = description, fontSize = 12.5.sp, color = OpalPalette.TextSecondary)
        val latestLabel = when {
            update -> if (isZh) "可更新至 ${OfficialPluginVersion.name(latest)}" else "Update available · ${OfficialPluginVersion.name(latest)}"
            latest > 0 && version == latest -> if (isZh) "已是最新版本" else "Up to date"
            latest > 0 && latest < version -> if (isZh) "当前版本高于发布版本" else "Installed version is newer"
            latest > 0 -> if (isZh) "最新版本 · ${OfficialPluginVersion.name(latest)}" else "Latest · ${OfficialPluginVersion.name(latest)}"
            latest == OfficialPluginVersion.NOT_PUBLISHED -> if (isZh) "尚未发布" else "Not published"
            else -> if (isZh) "暂未确认最新版本" else "Latest version not verified"
        }
        if (supported && !bundled) OpalText(text = latestLabel, fontSize = 11.5.sp, color = OpalPalette.TextMuted)
        if (note.isNotEmpty()) OpalText(text = note, fontSize = 11.5.sp, color = OpalPalette.AccentAmber)
        if (supported && !bundled) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OpalButton(label = if (version > 0) {
                if (update) { if (isZh) "更新至 ${OfficialPluginVersion.name(latest)}" else "Update to ${OfficialPluginVersion.name(latest)}" }
                else if (isZh) "已安装" else "Installed"
            } else if (version == -2L) { if (isZh) "修复插件" else "Repair" }
            else if (isZh) "下载并安装" else "Download & install",
                compact = true, enabled = canInstall && latest > 0 && (version == 0L || version == -2L || update), onClick = install)
            if (version > 0 || version == -2L) OpalButton(label = if (isZh) "卸载" else "Uninstall",
                compact = true, filled = false, enabled = canRemove, onClick = remove)
        }
    }
}
