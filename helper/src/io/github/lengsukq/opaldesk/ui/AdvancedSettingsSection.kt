package io.github.lengsukq.opaldesk.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.ProfileConfigStore
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.protocol.DaemonStatus

/**
 * Flat inner content for [OpalCollapsibleSectionCard] in Tab 2 ("系统设置") combining 5-slot
 * selection, auto-match, slot renaming, and layout restore / window memory policies cleanly
 * without double-nested glass cards.
 */
@Composable
fun ConsoleSlotsAndLayoutContent(
    status: DaemonStatus,
    scene: CompositorScene,
) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        ProfileConfigStore.hydrate(ctx)
        BridgeClient.bindAppContext(ctx)
    }

    val storeState by ProfileConfigStore.stateFlow.collectAsState()
    val working = storeState.workingConfig
    val activeSlot = storeState.activeSavedSlot

    var editingProfileName by remember(activeSlot.id, activeSlot.name) { mutableStateOf(activeSlot.name) }
    var showRenameRow by remember(activeSlot.id) { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            storeState.slots.forEach { slot ->
                val selected = slot.id == storeState.activeSlotId
                val shape = RoundedCornerShape(13.dp)
                Column(
                    modifier = Modifier
                        .clip(shape)
                        .background(if (selected) OpalPalette.AccentBlue.copy(alpha = 0.18f) else OpalPalette.ChipFill)
                        .border(
                            width = if (selected) 1.2.dp else 0.75.dp,
                            color = if (selected) OpalPalette.AccentBlue else OpalPalette.BorderSubtle,
                            shape = shape,
                        )
                        .clickable {
                            BridgeClient.switchProfileSlotAndApplyDisplayAsync(ctx, slot.id) { loaded ->
                                Toast.makeText(ctx, ctx.getString(R.string.slot_loaded_toast, slot.id + 1, loaded.name), Toast.LENGTH_SHORT).show()
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    OpalText(
                        text = "${slot.id + 1}. ${slot.name}",
                        fontSize = 12.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) OpalPalette.AccentBlue else OpalPalette.TextPrimary,
                        maxLines = 1,
                    )
                    val resBadge = formatSlotResolutionSummary(slot, compact = true)
                    val dpiBadge = if (slot.globalCustomDpi > 0) "${slot.globalCustomDpi} DPI" else stringResource(R.string.slot_auto_dpi)
                    OpalText(
                        text = stringResource(R.string.slot_meta_line, resBadge, dpiBadge, slot.appCustomDpis.size, slot.savedLayout.size),
                        fontSize = 10.sp,
                        color = OpalPalette.TextMuted,
                        maxLines = 1,
                    )
                }
            }
        }

        OpalSwitchRow(
            title = stringResource(R.string.slot_auto_match_title),
            subtitle = stringResource(R.string.slot_auto_match_sub),
            checked = storeState.autoMatchTargetSlot,
            onCheckedChange = { ProfileConfigStore.setAutoMatchTargetSlot(ctx, it) },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            OpalText(
                text = stringResource(R.string.slot_current_summary, activeSlot.name, activeSlot.boundTargets.size, working.appWindowBounds.size),
                fontSize = 11.5.sp,
                color = OpalPalette.TextSecondary,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            OpalButton(
                label = stringResource(if (showRenameRow) R.string.common_collapse_short else R.string.common_rename),
                compact = true,
                filled = false,
                onClick = { showRenameRow = !showRenameRow },
            )
        }

        if (showRenameRow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OpalTextInput(
                    value = editingProfileName,
                    onValueChange = { editingProfileName = it },
                    placeholder = stringResource(R.string.slot_rename_placeholder),
                    modifier = Modifier.weight(1f),
                )
                OpalButton(
                    label = stringResource(R.string.slot_save_name),
                    compact = true,
                    onClick = {
                        ProfileConfigStore.renameSlot(ctx, activeSlot.id, editingProfileName)
                        showRenameRow = false
                        Toast.makeText(ctx, ctx.getString(R.string.slot_name_updated_toast), Toast.LENGTH_SHORT).show()
                    },
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.75.dp)
                .background(OpalPalette.DividerColor),
        )

        OpalSwitchRow(
            title = stringResource(R.string.slot_keep_layout_title),
            subtitle = stringResource(R.string.slot_keep_layout_sub),
            checked = working.keepLayoutOnExit,
            onCheckedChange = { ProfileConfigStore.setWorkingKeepLayoutOnExit(it) },
        )
        OpalSwitchRow(
            title = stringResource(R.string.slot_auto_restore_title),
            subtitle = stringResource(R.string.slot_auto_restore_sub),
            checked = working.autoRestoreLayout,
            onCheckedChange = { ProfileConfigStore.setWorkingAutoRestoreLayout(it) },
        )

        if (activeSlot.stageWorkspace?.enabled == true && !activeSlot.stageWorkspace.groups.isEmpty()) {
            StageSlotRestoreButton(activeSlot, status.connected)
        }
        if (activeSlot.stageWorkspace?.enabled != true && activeSlot.savedLayout.isNotEmpty()) {
            OpalButton(
                label = stringResource(R.string.slot_restore_now_btn, activeSlot.id + 1, activeSlot.savedLayout.size),
                compact = true,
                filled = false,
                accent = OpalPalette.AccentEmerald,
                enabled = status.connected,
                onClick = {
                    BridgeClient.restoreSavedLayoutAsync(activeSlot, status.canvasWidth, status.canvasHeight) { count ->
                        Toast.makeText(ctx, ctx.getString(R.string.slot_restored_toast, count), Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * Compact horizontal 1–5 configuration slot quick-switcher strip shared by the Home Dashboard
 * and Desktop Control Center.
 */
@Composable
fun QuickSlotSwitcherStrip(
    compact: Boolean = false,
    showRestoreButton: Boolean = false,
    canvasW: Int = 1920,
    canvasH: Int = 1200,
    onSlotSelected: ((Int) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val storeState by ProfileConfigStore.stateFlow.collectAsState()
    val activeSlot = storeState.activeSavedSlot

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OpalText(
                    text = stringResource(R.string.slot_quick_title),
                    fontSize = if (compact) 11.5.sp else 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.TextSecondary,
                )
                OpalText(
                    text = stringResource(if (storeState.autoMatchTargetSlot) R.string.slot_quick_auto_on else R.string.slot_quick_manual),
                    fontSize = 10.sp,
                    color = if (storeState.autoMatchTargetSlot) OpalPalette.AccentEmerald else OpalPalette.TextMuted,
                )
                OpalText(
                    text = "· ${formatSlotResolutionSummary(activeSlot, compact = true)}",
                    fontSize = 10.sp,
                    color = if (activeSlot.autoCustomResolutionEnabled || activeSlot.externalNative1To1) {
                        OpalPalette.AccentCyan
                    } else {
                        OpalPalette.TextMuted
                    },
                    maxLines = 1,
                )
            }
            if (showRestoreButton && activeSlot.stageWorkspace?.enabled == true && activeSlot.stageWorkspace.groups.isNotEmpty()) {
                OpalText(stringResource(R.string.stage_slot_restore), fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.AccentBlue, modifier = Modifier.clickable {
                        if (ProfileConfigStore.requestStageRestore(activeSlot.id))
                            Toast.makeText(ctx, ctx.getString(R.string.stage_slot_restore_requested), Toast.LENGTH_SHORT).show()
                    }.padding(horizontal = 6.dp, vertical = 2.dp))
            }
            if (showRestoreButton && activeSlot.stageWorkspace?.enabled != true && activeSlot.savedLayout.isNotEmpty()) {
                OpalText(
                    text = stringResource(R.string.slot_quick_restore, activeSlot.savedLayout.size),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.AccentBlue,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            BridgeClient.restoreSavedLayoutAsync(activeSlot, canvasW, canvasH) { count ->
                                Toast.makeText(ctx, ctx.getString(R.string.slot_restored_toast, count), Toast.LENGTH_SHORT).show()
                            }
                        }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            storeState.slots.forEach { slot ->
                val selected = slot.id == storeState.activeSlotId
                val pillShape = RoundedCornerShape(10.dp)
                Box(
                    modifier = Modifier
                        .clip(pillShape)
                        .background(if (selected) OpalPalette.AccentBlue.copy(alpha = 0.18f) else OpalPalette.ChipFill)
                        .border(
                            width = if (selected) 1.1.dp else 0.7.dp,
                            color = if (selected) OpalPalette.AccentBlue else OpalPalette.BorderHairline,
                            shape = pillShape,
                        )
                        .clickable {
                            BridgeClient.switchProfileSlotAndApplyDisplayAsync(ctx, slot.id) { loaded ->
                                Toast.makeText(ctx, ctx.getString(R.string.slot_switched_toast, slot.id + 1, loaded.name), Toast.LENGTH_SHORT).show()
                            }
                            onSlotSelected?.invoke(slot.id)
                        }
                        .padding(horizontal = if (compact) 9.dp else 10.dp, vertical = if (compact) 5.dp else 6.dp),
                ) {
                    OpalText(
                        text = "${slot.id + 1}. ${slot.name}",
                        fontSize = if (compact) 11.sp else 11.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) OpalPalette.AccentBlue else OpalPalette.TextPrimary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun StageSlotRestoreButton(slot: io.github.lengsukq.opaldesk.prefs.WorkspaceProfileConfig, connected: Boolean) {
    val ctx = LocalContext.current
    OpalButton(label = stringResource(R.string.stage_slot_restore), compact = true, filled = false,
        enabled = connected, onClick = {
            if (ProfileConfigStore.requestStageRestore(slot.id))
                Toast.makeText(ctx, ctx.getString(R.string.stage_slot_restore_requested), Toast.LENGTH_SHORT).show()
        })
}
