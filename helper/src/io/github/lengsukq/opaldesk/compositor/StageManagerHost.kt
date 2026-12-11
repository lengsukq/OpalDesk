package io.github.lengsukq.opaldesk.compositor

import android.widget.Toast
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.performWindowActionSync
import io.github.lengsukq.opaldesk.updateWindowFrameSync
import io.github.lengsukq.opaldesk.protocol.WindowRect
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import kotlin.math.roundToInt
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.ProfileConfigStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Stage Manager is an opt-in desktop window mode. It reuses daemon minimize/focus rather
 * than opening, closing, or reallocating apps itself. A group switch is serialized;
 * failures compensate completed IPC actions before accepting another switch.
 */
@Composable
internal fun StageManagerHost(
    ui: WorkspaceUiState,
    scene: CompositorScene,
    connected: Boolean,
    showPanel: Boolean,
    railWidthDp: Float,
    towardRight: Boolean,
    canvasW: Int,
    canvasH: Int,
    stageWorkArea: WindowRect?,
    railTopInsetDp: Float,
    railBottomInsetDp: Float,
    railSideInsetDp: Float,
    railRightInsetDp: Float,
    autoHideRail: Boolean,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberDesktopCommandScope()
    val language by AppPrefs.languagePrefFlow.collectAsState()
    val zh = io.github.lengsukq.opaldesk.settings.isDexSettingsZh(language)
    fun label(zhText: String, en: String) = if (zh) zhText else en
    val density = LocalDensity.current
    val state = ui.stage.groups
    val busy = ui.stage.busy

    // A renderer/Activity may be recreated while the daemon still owns live parked tasks.
    // If Stage is no longer enabled, unpark those tasks instead of stranding them invisibly.
    val orphanedParkedIds = if (!ui.stageRequested && state == null && !busy)
        scene.windows.filter { it.stageParked }.map { it.windowId }.sorted() else emptyList()
    LaunchedEffect(connected, orphanedParkedIds) {
        if (connected && orphanedParkedIds.isNotEmpty()) withContext(Dispatchers.IO) {
            for (id in orphanedParkedIds) {
                BridgeClient.updateWindowFrameSync(id, 0, 0, 0, 0, BridgeProtocol.Presentation.STAGE_RESTORE)
                BridgeClient.performWindowActionSync(id, BridgeProtocol.WinAction.FOCUS)
            }
            BridgeClient.refreshSceneSnapshot()
        }
    }

    fun planForGroup(groupId: Int, windows: List<io.github.lengsukq.opaldesk.protocol.CompositorWindow>): Pair<StageLayoutStamp, Map<Int, WindowRect>>? {
        val area = stageWorkArea ?: return null
        val ids = windows.map { it.windowId }.sorted()
        val stamp = StageLayoutStamp(area, ids.toSet())
        if (ui.stage.layoutStamps[groupId] == stamp || ui.stage.layoutFailures[groupId] == stamp) return null
        val pending = ui.stage.pendingSplit?.takeIf { it.assist.groupId == groupId }
        val companion = pending?.let { selection -> windows.firstOrNull { it.appKey == selection.appKey && it.windowId !in selection.assist.occupied } }
        val filled = if (pending != null && companion != null &&
            windows.filter { it.windowId in pending.assist.occupied }.associate { it.windowId to it.frame } == pending.assist.occupied) {
            StageVacancyPolicy.fill(pending, companion.windowId, ids.toSet(), area)
        } else null
        val frames = filled ?: StageWorkspaceLayout.planRemembered(ids, area, with(density) { 8.dp.roundToPx() }, ui.stage.savedLayouts[groupId])
        return stamp to frames
    }

    fun completeSplit(groupId: Int, frames: Map<Int, WindowRect>) {
        val selection = ui.stage.pendingSplit?.takeIf { it.assist.groupId == groupId } ?: return
        val snapshot = BridgeClient.sceneFlow.value
        val companion = snapshot.windows.firstOrNull { it.appKey == selection.appKey && it.windowId in frames && it.windowId !in selection.assist.occupied } ?: return
        ui.stage.pendingSplit = null
        ui.stage.joinNextAppKey = null
        val expected = StageVacancyPolicy.fill(selection, companion.windowId, frames.keys, selection.assist.area)
        val actual = snapshot.visibleWindows.filter { it.windowId in frames }.associate { it.windowId to it.frame }
        val continuation = if (expected == frames && actual == frames) StageVacancyPolicy.remaining(selection, frames) else null
        ui.stage.splitAssist = continuation
        // Save the mixed half/quarter layout before the next group reconciliation.
        if (expected == frames) ui.stage.savedLayouts[groupId] = StageSavedLayout(selection.assist.area, frames, companion.windowId, true)
    }

    fun placeActiveWindows(active: StageTaskGroups) {
        if (!connected || ui.stage.busy || !ui.stageRequested) return
        val snapshot = BridgeClient.sceneFlow.value
        val visible = snapshot.visibleWindows.filter { it.windowId in active.active.windows }
        val (stamp, frames) = planForGroup(active.activeId, visible) ?: return
        // Stage layout is a transient daemon frame command. It neither changes the
        // saved ordinary desktop geometry nor raises windows during automatic layout.
        if (frames.isEmpty()) { ui.stage.layoutStamps[active.activeId] = stamp; return }
        ui.stage.busy = true
        visible.filter { frames[it.windowId] != it.frame }.forEach { LiveWindowPreviewRegistry.armResizeBridgeSync(it.windowId) }
        scope.launch {
            try {
                val applied = withContext(Dispatchers.IO) {
                    val success = mutableSetOf<Int>()
                    for ((id, frame) in frames) {
                        if (applyStageFrameWithRetry(id, frame)) success.add(id)
                    }
                    BridgeClient.refreshSceneSnapshot()
                    success
                }
                ui.stage.managedWindows.addAll(applied)
                if (applied.size == frames.size) {
                    ui.stage.layoutStamps[active.activeId] = stamp
                    ui.stage.layoutFailures.remove(active.activeId)
                    completeSplit(active.activeId, frames)
                } else {
                    ui.stage.layoutFailures[active.activeId] = stamp
                    Toast.makeText(ctx, label("部分窗口未能调整，使用整理布局重试", "Some windows could not fit; retry with a layout preset"), Toast.LENGTH_SHORT).show()
                }
            } finally {
                ui.stage.busy = false
            }
        }
    }

    fun transition(next: StageTaskGroups, target: Int, disable: Boolean = false, explicit: Boolean = false, afterSuccess: () -> Unit = {}, afterFailure: () -> Unit = {}) {
        if (ui.stage.busy || !connected) return
        val current = ui.stage.groups ?: return
        val latest = BridgeClient.sceneFlow.value
        val existing = latest.windows.map { it.windowId }.toSet()
        val visible = latest.visibleWindows.map { it.windowId }.toSet()
        val planned = if (disable) StageTransition(emptySet(), current.hiddenByStage intersect existing)
            else next.transition(target, visible) ?: return
        val targetMembers = next.groups.firstOrNull { it.id == target }?.windows.orEmpty()
        val selectedCompanion = ui.stage.pendingSplit?.takeIf { it.assist.groupId == target }?.let { selection ->
            latest.windows.firstOrNull { it.appKey == selection.appKey && it.windowId in targetMembers }?.windowId
        }
        val change = when {
            !disable && selectedCompanion != null && selectedCompanion !in visible -> planned.copy(restore = planned.restore + selectedCompanion)
            !disable && explicit && planned.restore.isEmpty() && (targetMembers intersect visible).isEmpty() -> planned.copy(restore = targetMembers intersect existing)
            else -> planned
        }
        val targetVisible = (visible - change.minimize) + change.restore
        val layout = if (disable) null else planForGroup(target, latest.windows.filter { it.windowId in targetVisible && it.windowId in targetMembers })
        val targetFrames = layout?.second.orEmpty()
        ui.stage.busy = true
        val outgoing = latest.windows.filter { it.windowId in change.minimize }.take(6).mapNotNull { win ->
            LiveWindowPreviewRegistry.captureLivePreview(win.windowId)?.takeUnless { it.isRecycled }?.let {
                StageWindowGhost(win.windowId, win.frame, it, ui.stage.dropTargets[next.groups.firstOrNull { group -> win.windowId in group.windows }?.id], false)
            }
        }
        val incoming = latest.windows.filter { it.windowId in change.restore }.take(6).mapNotNull { win ->
            LiveWindowPreviewRegistry.getCachedPreview(win.windowId)?.takeUnless { it.isRecycled }?.let {
                StageWindowGhost(win.windowId, targetFrames[win.windowId] ?: win.frame, it, ui.stage.dropTargets[target], true)
            }
        }
        ui.stage.ghosts = outgoing + incoming
        val managed = ui.stage.managedWindows.toSet()
        val priorFocus = latest.focusedWindow?.windowId
        val savedFocus = ui.stage.savedLayouts[target]?.focusId
        scope.launch {
            try {
            val outcome = withContext(Dispatchers.IO) {
                val stageApplied = mutableSetOf<Int>()
                val minimized = mutableSetOf<Int>()
                val restored = mutableSetOf<Int>()
                var ok = true
                for (id in change.minimize) {
                    if (BridgeClient.performWindowActionSync(id, BridgeProtocol.WinAction.STAGE_PARK)) minimized.add(id)
                    else { ok = false; break }
                }
                if (ok && !disable) {
                    // Fit the incoming task before it becomes visible, eliminating the
                    // small-window flash on a first switch.
                    for ((id, frame) in targetFrames) {
                        if (applyStageFrameWithRetry(id, frame)) stageApplied.add(id)
                        else { ok = false; break }
                    }
                }
                if (ok) {
                    val ordered = latest.windows.filter { it.windowId in change.restore }.sortedBy { it.zOrder }
                    for (win in ordered) {
                        if (BridgeClient.performWindowActionSync(win.windowId, BridgeProtocol.WinAction.FOCUS)) restored.add(win.windowId)
                        else { ok = false; break }
                    }
                }
                if (ok && !disable) {
                    val focus = savedFocus?.takeIf { it in targetVisible && it in targetMembers }
                    if (focus != null) BridgeClient.performWindowActionSync(focus, BridgeProtocol.WinAction.FOCUS)
                }
                if (!ok) {
                    // Roll back geometry as well as visibility. A failed newly managed
                    // window releases its transient stage state; existing stage windows keep theirs.
                    for (id in stageApplied.toList()) {
                        val prior = latest.windows.firstOrNull { it.windowId == id } ?: continue
                        val reverted = if (id in managed) applyStageFrameWithRetry(id, prior.frame)
                            else BridgeClient.updateWindowFrameSync(id, 0, 0, 0, 0, BridgeProtocol.Presentation.STAGE_RESTORE)
                        if (reverted && id !in managed) stageApplied.remove(id)
                    }
                    for (id in restored.toList()) if (BridgeClient.performWindowActionSync(id, BridgeProtocol.WinAction.STAGE_PARK)) restored.remove(id)
                    for (id in minimized.toList()) if (BridgeClient.performWindowActionSync(id, BridgeProtocol.WinAction.FOCUS)) minimized.remove(id)
                    priorFocus?.let { BridgeClient.performWindowActionSync(it, BridgeProtocol.WinAction.FOCUS) }
                }
                val failedRestore = mutableSetOf<Int>()
                if (ok && disable) {
                    // Restore both visible and manually minimized stage windows without focusing them.
                    for (id in managed intersect existing) {
                        if (!BridgeClient.updateWindowFrameSync(id, 0, 0, 0, 0, BridgeProtocol.Presentation.STAGE_RESTORE) && !BridgeClient.updateWindowFrameSync(id, 0, 0, 0, 0, BridgeProtocol.Presentation.STAGE_RESTORE)) failedRestore.add(id)
                    }
                }
                BridgeClient.refreshSceneSnapshot()
                StageSwitchResult(ok, minimized.toSet(), restored.toSet(), stageApplied, failedRestore)
            }
            ui.stage.managedWindows.addAll(outcome.stageApplied)
            if (layout != null && outcome.ok && outcome.stageApplied.containsAll(targetFrames.keys)) {
                ui.stage.layoutStamps[target] = layout.first
                ui.stage.layoutFailures.remove(target)
                completeSplit(target, targetFrames)
            } else if (layout != null && !outcome.ok) ui.stage.layoutFailures[target] = layout.first
            if (outcome.ok) {
                ui.stage.groups = if (disable) null else next.applied(target, outcome.minimized, outcome.restored)
                if (target != current.activeId) ui.stage.failedRestoreGroup = null
                if (disable) {
                    ui.stage.layoutStamps.clear()
                    ui.stage.savedLayouts.clear()
                    ui.stage.layoutFailures.clear()
                    ui.stage.clearTransientRequests()
                    ui.stage.managedWindows.clear()
                    ui.stage.managedWindows.addAll(outcome.failedRestore)
                    ui.stage.railRevealed = false
                    if (outcome.failedRestore.isNotEmpty()) Toast.makeText(ctx, label("部分原窗口布局未恢复", "Some original layouts could not be restored"), Toast.LENGTH_SHORT).show()
                }
            } else {
                ui.stage.ghosts = emptyList()
                ui.stage.groups = current.applied(current.activeId, outcome.minimized, outcome.restored)
                ui.stageRequested = true
                ui.stage.splitAssist = null
                ui.stage.pendingSplit = null
                ui.stage.catalogLaunch = null
                ui.stage.catalogReturnGroup = null
                Toast.makeText(ctx, label("任务组切换失败，已尝试恢复窗口", "Group switch failed; window recovery attempted"), Toast.LENGTH_SHORT).show()
            }
            if (outcome.ok) afterSuccess() else afterFailure()
            } finally { ui.stage.busy = false }
        }
    }

    fun materializeActive(groups: StageTaskGroups, area: WindowRect) {
        if (groups.active.deferred.isEmpty() || ui.stage.busy || ui.stage.failedRestoreGroup == groups.activeId) return
        ui.stage.busy = true
        scope.launch {
            try {
                restoreStageGroup(ui, groups, area, ::applyStageFrameWithRetry) {
                    Toast.makeText(ctx, label("部分应用无法恢复，切换任务组后可重试", "Some apps could not be restored; switch groups to retry"), Toast.LENGTH_SHORT).show()
                }
            } finally { ui.stage.busy = false }
        }
    }

    LaunchedEffect(connected, ui.stageRequested, busy, scene, stageWorkArea, ui.stage.slotRestore, ui.stage.slotRevision) {
        if (!connected) {
            if (!busy) { ui.stageRequested = false; ui.stage.ghosts = emptyList(); ui.stage.clearTransientRequests() }
            return@LaunchedEffect
        }
        if (busy || ui.stage.slotRevision != ProfileConfigStore.stateFlow.value.loadRevision) return@LaunchedEffect
        if (ui.stage.catalogLaunch != null && (ui.stage.groups?.active?.deferred.isNullOrEmpty() || ui.stage.failedRestoreGroup == ui.stage.groups?.activeId)) return@LaunchedEffect
        val current = ui.stage.groups
        val savedSlot = ui.stage.slotRestore
        if (ui.stageRequested && savedSlot != null) {
            val area = stageWorkArea ?: return@LaunchedEffect
            val plan = StageSlotPolicy.prepare(savedSlot, BridgeClient.sceneFlow.value, area, current) { label("任务组 $it", "Group $it") }
            val oldLayouts = ui.stage.savedLayouts.toMap()
            val oldStamps = ui.stage.layoutStamps.toMap()
            val oldFailures = ui.stage.layoutFailures.toMap()
            ui.stage.clearTransientRequests()
            ui.stage.layoutStamps.clear()
            ui.stage.layoutFailures.clear()
            ui.stage.savedLayouts.clear()
            ui.stage.savedLayouts.putAll(plan.layouts)
            if (current == null) ui.stage.groups = plan.groups
            transition(plan.groups, plan.groups.activeId, explicit = true, afterSuccess = {
                ProfileConfigStore.finishStageTemplateRestore(ui.stage.slotRevision, true)
                ui.stage.slotRestore = null
            }, afterFailure = {
                ProfileConfigStore.finishStageTemplateRestore(ui.stage.slotRevision, false)
                ui.stage.savedLayouts.clear(); ui.stage.savedLayouts.putAll(oldLayouts)
                ui.stage.layoutStamps.clear(); ui.stage.layoutStamps.putAll(oldStamps)
                ui.stage.layoutFailures.clear(); ui.stage.layoutFailures.putAll(oldFailures)
                ui.stage.slotRestore = null
                ui.stage.failedSlotRevision = ui.stage.slotRevision
                if (current == null) ui.stage.groups = null
            })
            return@LaunchedEffect
        }
        if (current == null && ui.stage.managedWindows.isNotEmpty()) {
            // A failed exit restore remains pending instead of being silently forgotten.
            // Retry once on the next scene/connection change; avoid a tight busy loop.
            val existing = scene.windows.map { it.windowId }.toSet()
            val pending = ui.stage.managedWindows intersect existing
            ui.stage.managedWindows.retainAll(existing)
            if (pending.isNotEmpty()) {
                val recovered = withContext(Dispatchers.IO) {
                    pending.filter { BridgeClient.updateWindowFrameSync(it, 0, 0, 0, 0, BridgeProtocol.Presentation.STAGE_RESTORE) }
                }
                ui.stage.managedWindows.removeAll(recovered.toSet())
            }
            if (ui.stage.managedWindows.isNotEmpty()) return@LaunchedEffect
        }
        if (ui.stageRequested && current == null) {
            val initial = StageTaskGroups.startDesktop(scene.windows.map { it.windowId }, scene.focusedWindow?.windowId, scene.visibleWindows.map { it.windowId }.toSet(), scene.windows.associate { it.windowId to it.appKey }) { label("任务组 $it", "Group $it") }
                .copy(hiddenByStage = scene.windows.filter { it.stageParked }.map { it.windowId }.toSet())
            ui.stage.groups = initial
            transition(initial, initial.activeId)
        } else if (!ui.stageRequested && current != null) {
            transition(current, current.activeId, disable = true)
        } else if (current != null) {
            if (ui.stageRequested && current.active.deferred.isNotEmpty() && ui.stage.failedRestoreGroup != current.activeId) {
                stageWorkArea?.let { materializeActive(current, it) }
                return@LaunchedEffect
            }
            val existing = scene.windows.map { it.windowId }.toSet()
            val visible = scene.visibleWindows.map { it.windowId }.toSet()
            ui.stage.managedWindows.retainAll(existing)
            ui.stage.layoutStamps.keys.retainAll(current.groups.map { it.id }.toSet())
            ui.stage.savedLayouts.keys.retainAll(current.groups.map { it.id }.toSet())
            ui.stage.layoutFailures.keys.retainAll(current.groups.map { it.id }.toSet())
            val joinIds = scene.windows.filter { it.appKey == ui.stage.joinNextAppKey }.map { it.windowId }.toSet()
            val joined = if (joinIds.isNotEmpty()) current.joinUnassigned(joinIds, scene.windows.associate { it.windowId to it.appKey }).also { ui.stage.joinNextAppKey = null } else current
            val assigned = joined.groups.flatMap { it.windows }.toMutableSet()
            val fresh = scene.windows.filterNot { it.windowId in assigned }
            val adopted = joined.groups.map { group ->
                val matches = group.deferred.mapNotNull { entry ->
                    fresh.firstOrNull { it.appKey == StageSlotPolicy.key(entry) && it.windowId !in assigned }?.let { win ->
                        assigned.add(win.windowId)
                        win to entry
                    }
                }
                if (matches.isNotEmpty() && stageWorkArea != null) {
                    val saved = ui.stage.savedLayouts[group.id]
                    val frames = saved?.frames?.mapValues { StageWorkspaceLayout.remap(it.value, saved.area, stageWorkArea) }.orEmpty() +
                        matches.associate { (win, entry) -> win.windowId to StageSlotPolicy.frame(entry, stageWorkArea) }
                    ui.stage.savedLayouts[group.id] = StageSavedLayout(stageWorkArea, frames,
                        matches.firstOrNull { it.first.appKey == group.deferredFocusKey }?.first?.windowId ?: saved?.focusId, true)
                }
                val matchedKeys = matches.map { it.first.appKey }.toSet()
                group.copy(windows = group.windows + matches.map { it.first.windowId },
                    deferred = group.deferred.filterNot { StageSlotPolicy.key(it) in matchedKeys })
            }
            val prepared = joined.copy(groups = adopted)
            val next = prepared.reconcileDesktop(existing, visible, scene.focusedWindow?.windowId, scene.windows.associate { it.windowId to it.appKey }) { label("任务组 $it", "Group $it") }
            if (next.first.activeId != current.activeId || next.second != current.activeId || next.first.transition(next.second, visible)?.minimize?.isNotEmpty() == true) {
                transition(next.first, next.second)
            } else {
                if (next.first != current) ui.stage.groups = next.first
                val area = stageWorkArea
                val activeWindows = scene.visibleWindows.filter { it.windowId in next.first.active.windows && !it.isFullscreen }
                val stamp = ui.stage.layoutStamps[next.first.activeId]
                if (area != null && stamp == StageLayoutStamp(area, activeWindows.map { it.windowId }.toSet()) && activeWindows.isNotEmpty()) {
                    val frames = activeWindows.associate { it.windowId to it.frame }
                    val defaults = StageWorkspaceLayout.defaultFrames(frames.keys.sorted(), area, with(density) { 8.dp.roundToPx() })
                    ui.stage.savedLayouts[next.first.activeId] = StageSavedLayout(area, frames,
                        scene.focusedWindow?.windowId?.takeIf { it in frames }, frames != defaults)
                }
                placeActiveWindows(next.first)
            }
        }
    }
    val request = ui.stage.moveRequest
    val frameRequest = ui.stage.frameRequest
    val tilingRequest = ui.stage.tilingRequest
    val snapRequest = ui.stage.snapRequest
    LaunchedEffect(frameRequest, tilingRequest, snapRequest, busy, connected) {
        if (ui.stage.busy || !connected || !ui.stageRequested || !StageLaunchController.isCurrent(ui.stage.slotRevision)) return@LaunchedEffect
        val active = ui.stage.groups ?: return@LaunchedEffect
        val area = stageWorkArea ?: return@LaunchedEffect
        if (frameRequest == null && tilingRequest == null && snapRequest == null) return@LaunchedEffect
        ui.stage.frameRequest = null
        ui.stage.tilingRequest = null
        ui.stage.snapRequest = null
        val snapshot = BridgeClient.sceneFlow.value
        if (snapRequest != null) {
            val owner = active.groups.firstOrNull { snapRequest.windowId in it.windows } ?: return@LaunchedEffect
            if (owner.id != active.activeId) {
                transition(active, owner.id, explicit = true, afterSuccess = { ui.stage.snapRequest = snapRequest })
                return@LaunchedEffect
            }
            if (snapshot.visibleWindows.none { it.windowId == snapRequest.windowId }) {
                ui.stage.busy = true
                scope.launch {
                    try {
                        val ok = withContext(Dispatchers.IO) {
                            BridgeClient.performWindowActionSync(snapRequest.windowId, BridgeProtocol.WinAction.FOCUS).also {
                                BridgeClient.refreshSceneSnapshot()
                            }
                        }
                        if (ok && BridgeClient.sceneFlow.value.visibleWindows.any { it.windowId == snapRequest.windowId }) ui.stage.snapRequest = snapRequest
                    } finally { ui.stage.busy = false }
                }
                return@LaunchedEffect
            }
        }
        val windows = snapshot.visibleWindows.filter { it.windowId in active.active.windows && !it.isFullscreen }
        val before = windows.associate { it.windowId to it.frame }
        if (frameRequest != null && !frameRequest.matches(active.activeId, ui.stage.slotRevision, area, active.active.windows, before)) {
            Toast.makeText(ctx, label("布局已变化，请重试", "Layout changed; try again"), Toast.LENGTH_SHORT).show()
            return@LaunchedEffect
        }
        val gap = with(density) { 8.dp.roundToPx() }
        val snapPlan = snapRequest?.let { StageQuickLayoutPolicy.snap(active.activeId, windows.map { it.windowId }, it, area, gap, before) }
            ?: if (snapRequest == null && frameRequest == null && tilingRequest == WindowTilingLayout.SPLIT_4_GRID)
                StageQuickLayoutPolicy.grid(active.activeId, windows.sortedByDescending { it.zOrder }.map { it.windowId }, area, gap)
            else null
        if (snapRequest != null && snapPlan == null) return@LaunchedEffect
        if (tilingRequest != null && !StageQuickLayoutPolicy.canApplyPreset(tilingRequest, windows.size)) return@LaunchedEffect
        // A two-window preset with only one visible app previously returned the full
        // work area, making the split button appear to do nothing. Reuse split assist.
        val splitAssist = snapPlan?.assist ?: if (snapRequest == null && frameRequest == null && windows.size == 1 &&
            (tilingRequest == WindowTilingLayout.SPLIT_2_COLS || tilingRequest == WindowTilingLayout.SPLIT_2_MAIN_SIDE)) {
            val fraction = if (tilingRequest == WindowTilingLayout.SPLIT_2_MAIN_SIDE) 2f / 3f else .5f
            StageWorkspaceLayout.splitPair(area, area.left + (area.width * fraction).roundToInt(),
                with(density) { 8.dp.roundToPx() })?.let { (anchor, vacant) ->
                StageVacancyPolicy.assist(active.activeId, windows.single().windowId, area, mapOf(windows.single().windowId to anchor), listOf(vacant))
            }
        } else null
        val desired = snapPlan?.frames ?: frameRequest?.desired
            ?: splitAssist?.let { mapOf(it.anchorId to it.anchor) }
            ?: tilingRequest?.let { StageWorkspaceLayout.tiling(it, windows.sortedByDescending { win -> win.zOrder }.map { win -> win.windowId }, area, density.density) }.orEmpty()
        if (desired.isEmpty()) return@LaunchedEffect
        ui.stage.busy = true
        if (frameRequest != null) ui.stage.linkedPreview = desired
        ui.stage.splitAssist = null
        desired.filter { (id, frame) -> before[id] != frame }.keys.forEach { LiveWindowPreviewRegistry.armResizeBridgeSync(it) }
        scope.launch {
        try {
            val success = withContext(Dispatchers.IO) {
                val applied = mutableListOf<Int>()
                for ((id, raw) in desired) {
                    if (frameRequest != null && (!StageLaunchController.isCurrent(frameRequest.revision) ||
                        BridgeClient.sceneFlow.value.windows.none { it.windowId == id })) break
                    val frame = StageWorkspaceLayout.clamp(raw, area)
                    if (before[id] == frame || applyStageFrameWithRetry(id, frame)) applied.add(id) else break
                }
                BridgeClient.refreshSceneSnapshot()
                val actual = BridgeClient.sceneFlow.value.visibleWindows.filter { it.windowId in before }.associate { it.windowId to it.frame }
                val confirmed = applied.size == desired.size && (frameRequest == null ||
                    actual.keys == before.keys && desired.all { (id, frame) -> actual[id] == StageWorkspaceLayout.clamp(frame, area) })
                if (!confirmed) {
                    applied.forEach { id -> before[id]?.let { applyStageFrameWithRetry(id, it) } }
                    BridgeClient.refreshSceneSnapshot()
                }
                confirmed
            }
            if (success) {
                ui.stage.managedWindows.addAll(desired.keys)
                ui.stage.layoutStamps[active.activeId] = StageLayoutStamp(area, before.keys)
                ui.stage.layoutFailures.remove(active.activeId)
                val actual = BridgeClient.sceneFlow.value.visibleWindows.filter { it.windowId in before }.associate { it.windowId to it.frame }
                if (actual.keys == before.keys) {
                    ui.stage.savedLayouts[active.activeId] = StageSavedLayout(area, actual, snapshot.focusedWindow?.windowId, true)
                    if (frameRequest != null) ui.stage.linkedUndo = frameRequest.copy(before = actual,
                        desired = before.filterKeys { it in desired })
                }
                if (splitAssist != null && ui.stage.groups?.activeId == active.activeId && actual.keys == splitAssist.occupied.keys) {
                    ui.stage.splitAssist = StageVacancyPolicy.assist(active.activeId, splitAssist.anchorId, area, actual, splitAssist.vacancies)
                }
            } else Toast.makeText(ctx, label("布局调整失败", "Layout adjustment failed"), Toast.LENGTH_SHORT).show()
        } finally { ui.stage.linkedPreview = emptyMap(); ui.stage.busy = false }
        }
    }
    val selection = ui.stage.splitSelection
    LaunchedEffect(selection, busy) {
        if (selection == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.splitSelection = null
        val current = ui.stage.groups ?: return@LaunchedEffect
        val area = stageWorkArea ?: return@LaunchedEffect
        val snapshot = BridgeClient.sceneFlow.value
        val occupied = snapshot.visibleWindows.filter { it.windowId in current.active.windows && !it.isFullscreen }.associate { it.windowId to it.frame }
        if (!StageVacancyPolicy.matches(selection.assist, current.activeId, area, occupied) ||
            selection.target !in selection.assist.vacancies ||
            snapshot.windows.any { it.windowId in occupied && it.appKey == selection.appKey }) return@LaunchedEffect
        ui.stage.pendingSplit = selection
        ui.stage.catalogDrop = StageCatalogDrop(selection.appKey, current.activeId, selection.target)
    }
    val catalogDrop = ui.stage.catalogDrop
    LaunchedEffect(catalogDrop, busy, connected) {
        if (catalogDrop == null || busy || !connected || !ui.stageRequested ||
            ui.stage.slotRevision != ProfileConfigStore.stateFlow.value.loadRevision) return@LaunchedEffect
        ui.stage.catalogDrop = null
        val current = ui.stage.groups ?: return@LaunchedEffect
        val snapshot = BridgeClient.sceneFlow.value
        val appKey = catalogDrop.appKey
        val entry = ui.allApps.firstOrNull { it.appKey == appKey } ?: return@LaunchedEffect
        val requested = catalogDrop.groupId
        val isNew = requested == StageTaskGroups.NEW_GROUP_TARGET
        if (isNew && current.groups.size >= 16) {
            Toast.makeText(ctx, label("任务组数量已达上限", "Group limit reached"), Toast.LENGTH_SHORT).show()
            return@LaunchedEffect
        }
        val next = if (isNew) current.create(label("任务组 ${current.nextId}", "Group ${current.nextId}")) else current
        val targetId = if (isNew) current.nextId else requested
        val target = next.groups.firstOrNull { it.id == targetId } ?: return@LaunchedEffect
        val live = snapshot.windows.firstOrNull { it.windowId in target.windows && it.appKey == appKey }
        val deferred = target.deferred.any { StageSlotPolicy.key(it) == appKey }
        if (live != null || deferred) {
            ui.stage.pendingSplit = null
            Toast.makeText(ctx, label("该任务组已包含此应用", "This group already contains the app"), Toast.LENGTH_SHORT).show()
            if (targetId != current.activeId) transition(next, targetId, explicit = true, afterSuccess = {
                live?.let { BridgeClient.sendWindowActionAsync(it.windowId, BridgeProtocol.WinAction.FOCUS) }
            }) else live?.let { BridgeClient.sendWindowActionAsync(it.windowId, BridgeProtocol.WinAction.FOCUS) }
            return@LaunchedEffect
        }
        val request = catalogDrop.copy(groupId = targetId)
        ui.stage.catalogReturnGroup = current.activeId
        if (targetId == current.activeId) ui.stage.catalogLaunch = request
        else transition(next, targetId, explicit = true, afterSuccess = { ui.stage.catalogLaunch = request })
    }

    val catalogLaunch = ui.stage.catalogLaunch
    LaunchedEffect(catalogLaunch, busy, connected, stageWorkArea) {
        if (catalogLaunch == null || busy || !connected || !ui.stageRequested ||
            ui.stage.slotRevision != ProfileConfigStore.stateFlow.value.loadRevision) return@LaunchedEffect
        val area = stageWorkArea ?: return@LaunchedEffect
        val current = ui.stage.groups ?: return@LaunchedEffect
        // Restoring a saved group has priority over adding another app.
        if (current.active.deferred.isNotEmpty() && ui.stage.failedRestoreGroup != current.activeId) return@LaunchedEffect
        ui.stage.catalogLaunch = null
        if (current.activeId != catalogLaunch.groupId) { ui.stage.pendingSplit = null; return@LaunchedEffect }
        val entry = ui.allApps.firstOrNull { it.appKey == catalogLaunch.appKey } ?: return@LaunchedEffect
        val revision = ui.stage.slotRevision
        val prior = BridgeClient.sceneFlow.value
        val priorIds = prior.windows.map { it.windowId }.toSet()
        if (StageCatalogDropPolicy.duplicate(current.active, entry.appKey, prior.windows.associate { it.windowId to it.appKey })) return@LaunchedEffect
        val assist = ui.stage.pendingSplit?.takeIf { it.assist.groupId == current.activeId && it.appKey == entry.appKey }
        val vacancy = assist?.target?.takeIf { assist.assist.area == area &&
            StageVacancyPolicy.matches(assist.assist, current.activeId, area,
                prior.visibleWindows.filter { it.windowId in current.active.windows && !it.isFullscreen }.associate { it.windowId to it.frame }) }
        if (catalogLaunch.vacancy != null && vacancy == null) {
            ui.stage.pendingSplit = null
            Toast.makeText(ctx, label("分屏布局已变化，请重新选择", "Split layout changed; choose again"), Toast.LENGTH_SHORT).show()
            return@LaunchedEffect
        }
        val independent = prior.windows.any { it.appKey == entry.appKey }
        val previousGroup = ui.stage.catalogReturnGroup
        ui.stage.catalogReturnGroup = null
        ui.stage.busy = true
        scope.launch {
            var opened = -1
            var confirmed = false
            try {
                opened = withContext(Dispatchers.IO) {
                    val rect = vacancy
                    val id = BridgeClient.openWindow(entry.pkg, entry.activityClass,
                        rect?.left ?: 0, rect?.top ?: 0, rect?.right ?: 0, rect?.bottom ?: 0, entry.userId,
                        independent = independent)
                    if (id > 0 && id !in priorIds && rect != null) applyStageFrameWithRetry(id, rect)
                    BridgeClient.refreshSceneSnapshot()
                    id
                }
                if (opened <= 0 || opened in priorIds || ProfileConfigStore.stateFlow.value.loadRevision != revision ||
                    ui.stage.groups?.activeId != current.activeId) return@launch
                // Assign the returned ID directly. App-key matching would adopt a sibling instance.
                val live = ui.stage.groups ?: return@launch
                ui.stage.groups = live.copy(groups = live.groups.map {
                    if (it.id == current.activeId) it.copy(windows = it.windows + opened) else it
                })
                if (vacancy != null) ui.stage.managedWindows.add(opened)
                ui.stage.layoutStamps.remove(current.activeId)
                // The binder returns an allocated session before the Surface starts the Android task.
                // Wait for a distinct task and display; never treat a provisional session as success.
                confirmed = StageLaunchController.awaitConfirmed(opened, entry.appKey, revision)
                if (confirmed) AppPrefs.recordAppLaunch(ctx, entry.appKey)
            } finally {
                if (!confirmed) {
                    StageLaunchController.rollback(opened, priorIds, entry.appKey, revision)
                    if (ui.stage.slotRevision == revision) {
                        ui.stage.groups = ui.stage.groups?.let { groups ->
                            groups.copy(groups = groups.groups.map { it.copy(windows = it.windows - opened) })
                        }
                        ui.stage.pendingSplit = null
                        if (assist != null && ui.stage.groups?.activeId == assist.assist.groupId) ui.stage.splitAssist = assist.assist
                        if (previousGroup != null && previousGroup != current.activeId)
                            ui.stage.switchRequest = StageGroupSwitchRequest(previousGroup)
                        Toast.makeText(ctx, label("应用未能独立打开，已保留原有窗口", "App could not open independently; existing windows kept"), Toast.LENGTH_SHORT).show()
                    }
                }
                ui.stage.busy = false
            }
        }
    }

    val appDrop = ui.stage.appDropRequest
    LaunchedEffect(appDrop, busy) {
        if (appDrop == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.appDropRequest = null
        val current = ui.stage.groups ?: return@LaunchedEffect
        val (appKey, target) = appDrop
        if (current.groups.none { it.id == target }) { ui.stage.pendingSplit = null; return@LaunchedEffect }
        val running = BridgeClient.sceneFlow.value.windows.firstOrNull { it.appKey == appKey }
        val entry = ui.allApps.firstOrNull { it.appKey == appKey }
        if (running != null) {
            val group = current.groups.first { it.id == target }
            val existing = BridgeClient.sceneFlow.value.windows.firstOrNull { it.appKey == appKey && it.windowId in group.windows }
            if (existing != null) {
                transition(current, target, explicit = true, afterSuccess = { BridgeClient.sendWindowActionAsync(existing.windowId, BridgeProtocol.WinAction.FOCUS) })
                return@LaunchedEffect
            }
            if (group.deferred.any { StageSlotPolicy.key(it) == appKey }) {
                Toast.makeText(ctx, label("该任务组已包含此应用", "This group already contains the app"), Toast.LENGTH_SHORT).show()
                return@LaunchedEffect
            }
            val next = current.moveWindow(running.windowId, target)
            transition(next, target, explicit = true, afterSuccess = {
                BridgeClient.sendWindowActionAsync(running.windowId, BridgeProtocol.WinAction.FOCUS)
            })
        } else if (entry != null) {
            ui.stage.catalogDrop = StageCatalogDrop(entry.appKey, target)

        }
    }
    val switchRequest = ui.stage.switchRequest
    LaunchedEffect(switchRequest, busy) {
        if (switchRequest == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.switchRequest = null
        val focusId = switchRequest.focusId
        val targetId = switchRequest.groupId
        val current = ui.stage.groups ?: return@LaunchedEffect
        if (targetId != current.activeId && current.groups.any { it.id == targetId }) {
            ui.stage.splitAssist = null
            ui.stage.pendingSplit = null
            ui.stage.joinNextAppKey = null
            ui.stage.layoutFailures.remove(targetId)
            transition(current, targetId, explicit = true, afterSuccess = {
                if (focusId != null && current.groups.firstOrNull { it.id == targetId }?.windows?.contains(focusId) == true) {
                    BridgeClient.sendWindowActionAsync(focusId, BridgeProtocol.WinAction.FOCUS)
                }
            })
        }
    }
    LaunchedEffect(request, busy) {
        if (request == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.moveRequest = null
        val current = ui.stage.groups ?: return@LaunchedEffect
        if (request.second == StageTaskGroups.NEW_GROUP_TARGET && current.active.windows == setOf(request.first)) {
            val replacement = current.groups.firstOrNull { it.id != current.activeId && it.hasMembers }
            if (replacement != null) transition(current, replacement.id)
            else if (current.groups.size < 16) transition(current.create(label("任务组 ${current.nextId}", "Group ${current.nextId}")), current.nextId)
            return@LaunchedEffect
        }
        val targetGroup = current.groups.firstOrNull { it.id == request.second }
        val window = BridgeClient.sceneFlow.value.windows.firstOrNull { it.windowId == request.first }
        if (targetGroup != null && window != null && request.first !in targetGroup.windows &&
            StageCatalogDropPolicy.duplicate(targetGroup, window.appKey, BridgeClient.sceneFlow.value.windows.associate { it.windowId to it.appKey })) {
            Toast.makeText(ctx, label("目标任务组已包含此应用", "Target group already contains this app"), Toast.LENGTH_SHORT).show()
            return@LaunchedEffect
        }
        val next = if (request.second == StageTaskGroups.NEW_GROUP_TARGET) current.splitWindow(request.first, label("任务组 ${current.nextId}", "Group ${current.nextId}")) else current.moveWindow(request.first, request.second)
        if (next == current && request.second == StageTaskGroups.NEW_GROUP_TARGET) {
            BridgeClient.sendWindowActionAsync(request.first, BridgeProtocol.WinAction.MINIMIZE)
        }
        if (next != current) transition(next, current.activeId)
    }
    val mergeRequest = ui.stage.mergeRequest
    LaunchedEffect(mergeRequest, busy) {
        if (mergeRequest == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.mergeRequest = null
        val current = ui.stage.groups ?: return@LaunchedEffect
        val source = current.groups.firstOrNull { it.id == mergeRequest } ?: return@LaunchedEffect
        if (StageCatalogDropPolicy.conflicts(source, current.active, BridgeClient.sceneFlow.value.windows.associate { it.windowId to it.appKey })) {
            Toast.makeText(ctx, label("任务组存在相同应用，请先移除重复项", "Groups contain the same app; remove duplicates first"), Toast.LENGTH_SHORT).show()
            return@LaunchedEffect
        }
        transition(current.mergeIntoActive(mergeRequest), current.activeId)
    }
    StageTaskRail(ui, scene, connected, showPanel, railWidthDp, towardRight, canvasW, canvasH,
        railTopInsetDp, railBottomInsetDp, railSideInsetDp, railRightInsetDp, autoHideRail, modifier)
}

private data class StageSwitchResult(val ok: Boolean, val minimized: Set<Int>, val restored: Set<Int>, val stageApplied: Set<Int>, val failedRestore: Set<Int>)

private fun applyStageFrameWithRetry(id: Int, frame: WindowRect): Boolean =
    BridgeClient.updateWindowFrameSync(id, frame.left, frame.top, frame.right, frame.bottom, BridgeProtocol.Presentation.STAGE_AREA) ||
        BridgeClient.updateWindowFrameSync(id, frame.left, frame.top, frame.right, frame.bottom, BridgeProtocol.Presentation.STAGE_AREA)
