package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.performWindowActionSync
import io.github.lengsukq.opaldesk.prefs.SavedLayoutWindow
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.WindowRect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Restore one group only. Failed members remain deferred, without a tight automatic retry loop. */
internal suspend fun restoreStageGroup(ui: WorkspaceUiState, groups: StageTaskGroups, area: WindowRect,
    applyFrame: (Int, WindowRect) -> Boolean, onPartial: () -> Unit) {
    val group = groups.active
    val revision = ui.stage.slotRevision
    val oldFrames = ui.stage.savedLayouts[group.id]?.let { saved ->
        saved.frames.mapValues { StageWorkspaceLayout.remap(it.value, saved.area, area) }
    }.orEmpty()
    val opened = linkedMapOf<Int, WindowRect>()
    val succeeded = mutableSetOf<SavedLayoutWindow>()
    val taken = groups.groups.flatMap { it.windows }.toMutableSet()
    for (entry in group.deferred.sortedBy { it.zOrder }) {
        if (!StageLaunchController.isCurrent(revision) || ui.stage.groups?.activeId != group.id) break
        val rect = StageSlotPolicy.frame(entry, area)
        val key = StageSlotPolicy.key(entry)
        val prior = withContext(Dispatchers.IO) { BridgeClient.refreshSceneSnapshot() }
        val priorIds = prior.windows.map { it.windowId }.toSet()
        val existing = prior.windows.firstOrNull { it.appKey == key && it.geometryInstanceSlot == entry.geometryInstanceSlot && it.windowId !in taken }
            ?: prior.windows.firstOrNull { !entry.independentTask && entry.geometryInstanceSlot == 0 && it.appKey == key && it.windowId !in taken }
        val requestedSlot = entry.geometryInstanceSlot.takeUnless { slot ->
            !entry.independentTask && slot == 0 && prior.windows.any { it.appKey == key && it.geometryInstanceSlot == slot && it.windowId in taken }
        }
        var id = -1
        var success = false
        try {
            id = withContext(Dispatchers.IO) {
                val allocated = existing?.windowId ?: BridgeClient.openWindow(entry.pkg, entry.activityClass,
                    rect.left, rect.top, rect.right, rect.bottom, entry.userId,
                    independent = entry.independentTask || entry.geometryInstanceSlot > 0 || prior.windows.any { it.appKey == key },
                    geometryInstanceSlot = requestedSlot)
                BridgeClient.refreshSceneSnapshot()
                allocated
            }
            if (id <= 0 || id in taken || (existing == null && id in priorIds)) continue
            val applied = withContext(Dispatchers.IO) {
                val ok = applyFrame(id, rect)
                if (existing?.isMinimized == true) BridgeClient.performWindowActionSync(id, BridgeProtocol.WinAction.FOCUS)
                BridgeClient.refreshSceneSnapshot()
                ok
            }
            if (!applied || !StageLaunchController.awaitConfirmed(id, key, revision)) continue
            val latest = ui.stage.groups ?: break
            if (latest.activeId != group.id || !StageLaunchController.isCurrent(revision)) break
            taken.add(id)
            opened[id] = rect
            succeeded.add(entry)
            success = true
            ui.stage.managedWindows.add(id)
            ui.stage.groups = latest.copy(groups = latest.groups.map {
                if (it.id == group.id) it.copy(windows = it.windows + id, deferred = it.deferred - entry) else it
            })
        } finally {
            if (!success && existing == null) StageLaunchController.rollback(id, priorIds, key, revision)
        }
    }
    if (!StageLaunchController.isCurrent(revision) || ui.stage.groups?.activeId != group.id) return
    val latest = ui.stage.groups ?: return
    val current = BridgeClient.sceneFlow.value
    val ids = latest.active.windows intersect current.windows.map { it.windowId }.toSet()
    val frames = (oldFrames + opened).filterKeys { it in ids }
    val focus = current.windows.firstOrNull { it.windowId in ids && it.appKey == group.deferredFocusKey }?.windowId
    if (focus != null) withContext(Dispatchers.IO) {
        BridgeClient.performWindowActionSync(focus, BridgeProtocol.WinAction.FOCUS)
        BridgeClient.refreshSceneSnapshot()
    }
    ui.stage.savedLayouts[group.id] = StageSavedLayout(area, frames, focus, true)
    val actual = BridgeClient.sceneFlow.value.windows.filter { it.windowId in ids }.associate { it.windowId to it.frame }
    if (actual == frames) ui.stage.layoutStamps[group.id] = StageLayoutStamp(area, ids)
    else ui.stage.layoutStamps.remove(group.id)
    if (succeeded.size < group.deferred.size) {
        ui.stage.failedRestoreGroup = group.id
        onPartial()
    }
}
