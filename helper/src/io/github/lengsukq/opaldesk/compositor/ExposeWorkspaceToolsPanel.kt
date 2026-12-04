package io.github.lengsukq.opaldesk.compositor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.QuickSlotSwitcherStrip
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface

/**
 * Expandable Liquid Glass workspace utility drawer inside Mission Control (调度中心):
 * restores the streamlined Control Center window tools requested by users in one accessible place:
 * config profile slots, split-screen tiling presets, DPI/IME/Shortcuts, Guide, Console, and Exit DeX.
 */
@Composable
internal fun ExposeWorkspaceToolsPanel(
    totalWindows: Int,
    canvasW: Int,
    canvasH: Int,
    isCompactWidth: Boolean,
    showMoreTiling: Boolean,
    onToggleMoreTiling: () -> Unit,
    onApplyTilingLayout: (WindowTilingLayout) -> Unit,
    onOpenDpiSettings: () -> Unit,
    onOpenImeSettings: () -> Unit,
    onOpenKeyboardShortcuts: () -> Unit,
    onOpenGuide: () -> Unit,
    onOpenConsole: () -> Unit,
    onExitDesktop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val panelShape = RoundedCornerShape(22.dp)
    val cardShape = RoundedCornerShape(15.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = if (isCompactWidth) 420.dp else 480.dp)
            .liquidGlassSurface(
                shape = panelShape,
                fill = OpalPalette.LiquidPopoverFill,
                rim = OpalPalette.LiquidGlassRim,
                elevation = 20.dp,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (isCompactWidth) 14.dp else 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Config Profile Slots & Snapshot Restore
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(OpalPalette.ChipFill)
                .border(0.75.dp, OpalPalette.BorderHairline, cardShape)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            QuickSlotSwitcherStrip(
                compact = true,
                showRestoreButton = true,
                canvasW = canvasW,
                canvasH = canvasH,
            )
        }

        // 2. Multi-Window Tiling Presets
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(OpalPalette.ChipFill)
                .border(0.75.dp, OpalPalette.BorderHairline, cardShape)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OpalText(
                        text = stringResource(R.string.taskbar_cc_tiling_label),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OpalPalette.TextPrimary,
                    )
                    OpalText(
                        text = if (totalWindows > 0) {
                            stringResource(R.string.taskbar_tiling_sub_count, totalWindows)
                        } else {
                            stringResource(R.string.taskbar_tiling_sub_empty)
                        },
                        fontSize = 10.5.sp,
                        color = if (totalWindows > 0) OpalPalette.AccentCyan else OpalPalette.TextMuted,
                        maxLines = 1,
                    )
                }
                OpalText(
                    text = stringResource(
                        if (showMoreTiling) R.string.common_collapse else R.string.taskbar_cc_more_tiling,
                    ),
                    fontSize = 11.sp,
                    color = OpalPalette.AccentBlue,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(OpalPalette.ChipActiveFill)
                        .clickable(onClick = onToggleMoreTiling)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }

            val primaryTiles = listOf(
                WindowTilingLayout.SPLIT_2_COLS,
                WindowTilingLayout.SPLIT_2_MAIN_SIDE,
                WindowTilingLayout.SPLIT_3_COLS,
                WindowTilingLayout.SPLIT_4_GRID,
            )
            if (isCompactWidth || !showMoreTiling) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    primaryTiles.forEach { layout ->
                        TilingPresetTile(
                            layout = layout,
                            enabled = totalWindows > 0,
                            onClick = { onApplyTilingLayout(layout) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            if (showMoreTiling) {
                val allOrExtra = if (isCompactWidth) {
                    listOf(
                        WindowTilingLayout.SPLIT_3_MAIN_STACK,
                        WindowTilingLayout.SPLIT_4_COLS,
                        WindowTilingLayout.SPLIT_5_COLS,
                        WindowTilingLayout.SPLIT_6_GRID,
                        WindowTilingLayout.SPLIT_8_GRID,
                        WindowTilingLayout.CASCADE,
                    )
                } else {
                    listOf(
                        WindowTilingLayout.SPLIT_2_COLS,
                        WindowTilingLayout.SPLIT_2_MAIN_SIDE,
                        WindowTilingLayout.SPLIT_3_COLS,
                        WindowTilingLayout.SPLIT_3_MAIN_STACK,
                        WindowTilingLayout.SPLIT_4_COLS,
                        WindowTilingLayout.SPLIT_4_GRID,
                        WindowTilingLayout.SPLIT_5_COLS,
                        WindowTilingLayout.SPLIT_6_GRID,
                        WindowTilingLayout.SPLIT_8_GRID,
                        WindowTilingLayout.CASCADE,
                    )
                }
                val cols = if (isCompactWidth) 3 else 5
                allOrExtra.chunked(cols).forEach { row ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        row.forEach { layout ->
                            TilingPresetTile(
                                layout = layout,
                                enabled = totalWindows > 0,
                                onClick = { onApplyTilingLayout(layout) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(cols - row.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        // 3. Restored Quick Utility Pills (DPI / IME / Shortcuts + Guide / Console / Exit DeX)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OpalButton(
                    label = stringResource(R.string.taskbar_cc_guide),
                    compact = true,
                    filled = false,
                    accent = OpalPalette.AccentBlue,
                    onClick = onOpenGuide,
                    modifier = Modifier.weight(1f),
                )
                OpalButton(
                    label = stringResource(R.string.taskbar_cc_console),
                    compact = true,
                    filled = false,
                    onClick = onOpenConsole,
                    modifier = Modifier.weight(1f),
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
}
