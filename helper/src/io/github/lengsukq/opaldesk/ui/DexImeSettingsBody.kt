package io.github.lengsukq.opaldesk.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.ime.ImeEditorSnapshot
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.DexImeRuntimeState

@Composable
internal fun DexImeSettingsBody(
    connected: Boolean,
    imeState: DexImeRuntimeState,
    bridgeEditor: ImeEditorSnapshot,
    options: List<DexImeOption>,
    displayMode: Int,
    lockedImeId: String,
    muteHostOnCast: Boolean,
    hardKbdMode: Int,
    autoBridgeOnCast: Boolean,
    compact: Boolean,
    showDisplayModeSection: Boolean = true,
    onOpenSystemImeSettings: () -> Unit,
    onApplyConfig: (
        displayMode: Int,
        lockedImeId: String,
        muteHostOnCast: Boolean,
        hardKbdMode: Int,
        autoBridgeOnCast: Boolean,
        toastMsg: String,
    ) -> Unit,
) {
    val cardShape = RoundedCornerShape(13.dp)
    val sectionGap = if (compact) 8.dp else 10.dp

    Column(verticalArrangement = Arrangement.spacedBy(sectionGap)) {
        if (connected && imeState.synced) {
            LiveDaemonImeStatusCard(
                imeState = imeState,
                bridgeEditor = bridgeEditor,
                options = options,
                lockedImeId = lockedImeId,
                compact = compact,
                cardShape = cardShape,
            )
        }

        if (showDisplayModeSection) {
            ImeDisplayLocationCard(
                displayMode = displayMode,
                compact = compact,
                cardShape = cardShape,
                onSelectDisplayMode = { nextMode ->
                    onApplyConfig(
                        nextMode,
                        lockedImeId,
                        muteHostOnCast,
                        hardKbdMode,
                        autoBridgeOnCast,
                        "已切换输入法显示位置：${DexImeCatalog.displayModeTitle(nextMode)}",
                    )
                },
            )
        }

        LockedImeSelectorCard(
            imeState = imeState,
            options = options,
            lockedImeId = lockedImeId,
            compact = compact,
            cardShape = cardShape,
            onOpenSystemImeSettings = onOpenSystemImeSettings,
            onSelectLockedIme = { nextLockedId, toastMsg ->
                onApplyConfig(
                    displayMode,
                    nextLockedId,
                    muteHostOnCast,
                    hardKbdMode,
                    autoBridgeOnCast,
                    toastMsg,
                )
            },
        )
    }
}

@Composable
private fun LiveDaemonImeStatusCard(
    imeState: DexImeRuntimeState,
    bridgeEditor: ImeEditorSnapshot,
    options: List<DexImeOption>,
    lockedImeId: String,
    compact: Boolean,
    cardShape: RoundedCornerShape,
) {
    val activeLabel = DexImeCatalog.resolveLabel(imeState.currentImeId, options)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(OpalPalette.AccentBlue.copy(alpha = if (OpalPalette.isDark) 0.14f else 0.08f))
            .border(0.75.dp, OpalPalette.AccentBlue.copy(alpha = 0.28f), cardShape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(
                text = "当前输入法：$activeLabel",
                fontSize = if (compact) 11.5.sp else 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = OpalPalette.TextPrimary,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            OpalStatusBadge(
                label = DexImeCatalog.effectivePolicyBadge(imeState.effectiveWindowImePolicy),
                color = when (imeState.effectiveWindowImePolicy) {
                    BridgeProtocol.DisplayImePolicy.LOCAL -> OpalPalette.AccentEmerald
                    BridgeProtocol.DisplayImePolicy.HIDE -> OpalPalette.AccentAmber
                    else -> OpalPalette.TextSecondary
                },
            )
        }
        val lockSummary = when {
            imeState.yieldedToDisplay0 ->
                "当前在手机主屏输入，已临时让回原手机输入法（点回 DeX 窗口自动接管）"
            imeState.bridgeImeActive && bridgeEditor.inputActive && bridgeEditor.acceptingText ->
                "内置投屏直输通道运行中 · 已绑定输入框 (${bridgeEditor.packageName.ifEmpty { "窗口" }})"
            imeState.bridgeImeActive ->
                "内置投屏直输通道已生效 · 本机零弹窗，直输不污染剪贴板（退出自动恢复）"
            imeState.imeLockApplied &&
                imeState.effectiveWindowImePolicy == BridgeProtocol.DisplayImePolicy.LOCAL ->
                "已锁定 $activeLabel · 将在当前桌面 / 投屏画面内弹出（退出自动恢复）"
            imeState.imeLockApplied ->
                "已锁定 $activeLabel · 当前回退至手机主屏显示（退出自动恢复原输入法）"
            lockedImeId.isNotBlank() && !imeState.dexSessionActive ->
                "已预约锁定 · 进入 DeX 或投屏后自动切换"
            lockedImeId.isNotBlank() && imeState.dexSessionActive ->
                "锁定未生效（请确认所选输入法已在系统启用）"
            else -> "当前保持用户系统默认输入法（底层跨屏焦点防抢占已生效）"
        }
        val kbdNote = if (imeState.physicalKeyboardDetected) " · 已检测到实体/磁吸键盘" else ""
        OpalText(
            text = "$lockSummary$kbdNote",
            fontSize = if (compact) 10.sp else 11.sp,
            color = OpalPalette.TextSecondary,
        )
    }
}

@Composable
private fun ImeDisplayLocationCard(
    displayMode: Int,
    compact: Boolean,
    cardShape: RoundedCornerShape,
    onSelectDisplayMode: (Int) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(OpalPalette.ChipFill)
            .border(0.75.dp, OpalPalette.BorderHairline, cardShape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OpalText(
            text = "输入法显示位置",
            fontSize = if (compact) 11.5.sp else 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = OpalPalette.TextPrimary,
        )
        OpalSegmentedRow(
            options = listOf(
                DexImeCatalog.displayModeTitle(BridgeProtocol.DexImeDisplayMode.AUTO),
                DexImeCatalog.displayModeTitle(BridgeProtocol.DexImeDisplayMode.ALWAYS_LOCAL),
                DexImeCatalog.displayModeTitle(BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST),
            ),
            selectedIndex = displayMode.coerceIn(
                BridgeProtocol.DexImeDisplayMode.AUTO,
                BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST,
            ),
            onSelect = onSelectDisplayMode,
        )
        OpalText(
            text = DexImeCatalog.displayModeDescription(displayMode),
            fontSize = if (compact) 9.8.sp else 10.8.sp,
            color = OpalPalette.TextMuted,
        )
    }
}

@Composable
private fun LockedImeSelectorCard(
    imeState: DexImeRuntimeState,
    options: List<DexImeOption>,
    lockedImeId: String,
    compact: Boolean,
    cardShape: RoundedCornerShape,
    onOpenSystemImeSettings: () -> Unit,
    onSelectLockedIme: (lockedImeId: String, toastMsg: String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(OpalPalette.ChipFill)
            .border(0.75.dp, OpalPalette.BorderHairline, cardShape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                OpalText(
                    text = "输入法模式（自动 / 锁定）",
                    fontSize = if (compact) 11.5.sp else 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.TextPrimary,
                )
                OpalText(
                    text = "自动：投屏用对端输入法，本机 DeX 与外接屏直调本机输入法（优先推荐微信输入法）",
                    fontSize = if (compact) 9.8.sp else 10.8.sp,
                    color = OpalPalette.TextMuted,
                )
            }
            Spacer(Modifier.width(6.dp))
            OpalButton(
                label = "系统键盘",
                compact = true,
                filled = false,
                accent = OpalPalette.AccentBlue,
                onClick = onOpenSystemImeSettings,
            )
        }

        ImeRadioOptionRow(
            title = "自动（推荐）",
            subtitle = "投屏用对端输入法 · 本机 DeX 与外屏直调本机能力",
            selected = lockedImeId.isBlank(),
            isSystemCurrent = false,
            isBuiltInBridge = false,
            isRecommended = true,
            disabledWarning = false,
            compact = compact,
            onClick = { onSelectLockedIme("", "已切换为自动输入法模式") },
        )

        if (options.isEmpty()) {
            OpalText(
                text = "暂未读取到已启用的系统输入法，可点击右上角「系统键盘」检查或刷新",
                fontSize = 10.5.sp,
                color = OpalPalette.TextMuted,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        } else {
            options.forEach { opt ->
                Box(modifier = Modifier.fillMaxWidth().height(0.7.dp).background(OpalPalette.DividerColor))
                ImeRadioOptionRow(
                    title = opt.label,
                    subtitle = opt.packageName,
                    selected = lockedImeId == opt.id,
                    isSystemCurrent = imeState.synced && imeState.currentImeId == opt.id,
                    isBuiltInBridge = opt.isBuiltInBridge,
                    isRecommended = DexImeCatalog.isWeTypeIme(opt.id),
                    disabledWarning = !opt.enabledInSystem,
                    compact = compact,
                    onClick = {
                        onSelectLockedIme(opt.id, "已锁定输入法：${opt.label}（退出自动恢复）")
                    },
                )
            }
        }
    }
}

@Composable
private fun ImeRadioOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    isSystemCurrent: Boolean,
    isBuiltInBridge: Boolean,
    isRecommended: Boolean = false,
    disabledWarning: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val rowShape = RoundedCornerShape(9.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(rowShape)
            .background(
                if (selected) {
                    OpalPalette.AccentBlue.copy(alpha = if (OpalPalette.isDark) 0.18f else 0.10f)
                } else {
                    Color.Transparent
                },
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                OpalText(
                    text = title,
                    fontSize = if (compact) 12.sp else 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) OpalPalette.AccentBlue else OpalPalette.TextPrimary,
                    maxLines = 1,
                )
                if (isRecommended) {
                    ImeTagChip("推荐", OpalPalette.AccentEmerald)
                }
                if (isBuiltInBridge) {
                    ImeTagChip("投屏通道", OpalPalette.AccentCyan)
                }
                if (isSystemCurrent) {
                    ImeTagChip("当前", OpalPalette.AccentEmerald, bgAlpha = 0.14f)
                }
                if (disabledWarning) {
                    ImeTagChip("未启用", OpalPalette.AccentAmber)
                }
            }
            OpalText(
                text = subtitle,
                fontSize = if (compact) 9.8.sp else 10.8.sp,
                fontFamily = if (isBuiltInBridge) FontFamily.Default else FontFamily.Monospace,
                color = OpalPalette.TextMuted,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(if (selected) OpalPalette.AccentBlue else Color.Transparent)
                .border(
                    width = if (selected) 0.dp else 1.3.dp,
                    color = if (selected) OpalPalette.AccentBlue else OpalPalette.BorderSubtle,
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                OpalText(
                    text = "✓",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
private fun ImeTagChip(label: String, color: Color, bgAlpha: Float = 0.16f) {
    OpalText(
        text = label,
        fontSize = 9.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = color,
        modifier = Modifier
            .clip(CircleShape)
            .background(color.copy(alpha = bgAlpha))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

internal fun applyDexImeConfig(
    ctx: Context,
    connected: Boolean,
    displayMode: Int,
    lockedImeId: String,
    muteHostOnCast: Boolean,
    hardKbdMode: Int,
    autoBridgeOnCast: Boolean,
    successMessage: String,
) {
    BridgeClient.setDexImeConfigAsync(
        ctx = ctx,
        displayMode = displayMode,
        lockedImeId = lockedImeId,
        muteHostOnCast = muteHostOnCast,
        showWithHardKbd = hardKbdMode,
        autoBridgeImeOnCast = autoBridgeOnCast,
    ) { ok, _ ->
        val msg = when {
            !connected -> "已保存配置，激活守护服务后自动生效"
            ok -> successMessage
            else -> "配置已保存，但同步守护服务失败，请稍后重试"
        }
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    }
}

internal fun openSystemImeSettingsFallback(ctx: Context) {
    try {
        ctx.startActivity(
            Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (_: Throwable) {
        Toast.makeText(ctx, "无法打开系统输入法设置", Toast.LENGTH_SHORT).show()
    }
}
