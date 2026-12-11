package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.prefs.*
import io.github.lengsukq.opaldesk.protocol.AppProfileKey
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import kotlin.math.roundToInt

internal data class StageSlotPlan(val groups: StageTaskGroups, val layouts: Map<Int, StageSavedLayout>)

/** Snapshot/restore geometry and identities; IPC is owned by StageManagerHost. */
internal object StageSlotPolicy {
    fun key(entry: SavedLayoutWindow) = AppProfileKey.format(entry.pkg, entry.userId)
    fun matchesInstance(win: CompositorWindow, entry: SavedLayoutWindow): Boolean =
        win.appKey == key(entry) && (!entry.independentTask && entry.geometryInstanceSlot == 0 || win.geometryInstanceSlot == entry.geometryInstanceSlot)

    fun frame(entry: SavedLayoutWindow, area: WindowRect): WindowRect = StageWorkspaceLayout.clamp(
        WindowRect(
            area.left + (entry.leftRatio * area.width).roundToInt(),
            area.top + (entry.topRatio * area.height).roundToInt(),
            area.left + (entry.rightRatio * area.width).roundToInt(),
            area.top + (entry.bottomRatio * area.height).roundToInt(),
        ), area)

    fun entry(win: CompositorWindow, frame: WindowRect, area: WindowRect): SavedLayoutWindow {
        val rect = StageWorkspaceLayout.clamp(frame, area)
        return SavedLayoutWindow(pkg = win.pkg, activityClass = win.activityClass,
            leftRatio = (rect.left - area.left).toFloat() / area.width,
            topRatio = (rect.top - area.top).toFloat() / area.height,
            rightRatio = (rect.right - area.left).toFloat() / area.width,
            bottomRatio = (rect.bottom - area.top).toFloat() / area.height,
            zOrder = win.zOrder, userId = win.userId, geometryInstanceSlot = win.geometryInstanceSlot,
            independentTask = win.independentTask)
    }

    fun capture(groups: StageTaskGroups, scene: CompositorScene, area: WindowRect,
        layouts: Map<Int, StageSavedLayout>, config: StageModeConfig): SavedStageWorkspace {
        val saved = groups.groups.map { group ->
            val previous = layouts[group.id]
            val members = scene.windows.filter { it.windowId in group.windows }.sortedBy { it.zOrder }
            val entries = members.map { win ->
                val sourceArea = if (group.id == groups.activeId && !win.isMinimized && !win.isFullscreen) area else previous?.area ?: area
                val sourceFrame = if (group.id == groups.activeId && !win.isMinimized && !win.isFullscreen) win.frame
                    else previous?.frames?.get(win.windowId) ?: win.frame
                entry(win, sourceFrame, sourceArea)
            }
            val focus = if (group.id == groups.activeId) scene.focusedWindow?.takeIf { it.windowId in group.windows }?.appKey else null
            val rememberedFocus = members.firstOrNull { it.windowId == previous?.focusId }?.appKey
            SavedStageGroup(group.id, group.name, (entries + group.deferred).mapIndexed { index, entry -> entry.copy(zOrder = index) },
                focus ?: group.deferredFocusKey ?: rememberedFocus)
        }
        return StageWorkspaceCodec.sanitize(SavedStageWorkspace(true, config, saved, groups.activeId))
    }

    fun runningOnly(snapshot: SavedStageWorkspace, keys: Set<String>): SavedStageWorkspace =
        runningOnly(snapshot, keys.toList())

    fun runningOnly(snapshot: SavedStageWorkspace, keys: List<String>): SavedStageWorkspace {
        val remaining = keys.groupingBy { it }.eachCount().toMutableMap()
        // Match active group first, but retain the original ordering.
        val selected = snapshot.groups.sortedBy { it.id != snapshot.activeGroupId }.associate { group ->
            group.id to group.windows.filter {
                val key = key(it)
                val count = remaining[key] ?: 0
                if (count > 0) remaining[key] = count - 1
                count > 0
            }
        }
        return StageWorkspaceCodec.sanitize(snapshot.copy(groups = snapshot.groups.map {
            it.copy(windows = selected[it.id].orEmpty())
        }))
    }

    fun prepare(snapshot: SavedStageWorkspace, scene: CompositorScene, area: WindowRect,
        prior: StageTaskGroups?, name: (Int) -> String): StageSlotPlan {
        val saved = StageWorkspaceCodec.sanitize(snapshot)
        val available = scene.windows.toMutableList()
        val layouts = linkedMapOf<Int, StageSavedLayout>()
        val groups = saved.groups.map { group ->
            val matched = group.windows.mapNotNull { entry ->
                val oldMembers = prior?.groups?.firstOrNull { it.id == group.id }?.windows.orEmpty()
                val match = available.firstOrNull { it.windowId in oldMembers && matchesInstance(it, entry) && it.activityClass == entry.activityClass }
                    ?: available.firstOrNull { it.windowId in oldMembers && matchesInstance(it, entry) }
                    ?: available.firstOrNull { matchesInstance(it, entry) && it.activityClass == entry.activityClass }
                    ?: available.firstOrNull { matchesInstance(it, entry) }
                match?.also { available.remove(it) }?.let { it to entry }
            }
            val matchedEntries = matched.map { it.second }.toSet()
            val frames = matched.associate { (win, entry) -> win.windowId to frame(entry, area) }
            val focus = matched.firstOrNull { it.first.appKey == group.focusAppKey }?.first?.windowId
            if (frames.isNotEmpty()) layouts[group.id] = StageSavedLayout(area, frames, focus, true)
            StageTaskGroup(group.id, group.name, frames.keys, group.windows.filterNot { it in matchedEntries }, group.focusAppKey)
        }.toMutableList()
        var nextId = (groups.maxOfOrNull { it.id } ?: 0) + 1
        // Never close existing applications simply because they were absent from the saved slot.
        val extras = available.sortedBy { it.windowId }
        extras.forEach { win ->
            if (groups.size < StageWorkspaceCodec.MAX_GROUPS) {
                groups.add(StageTaskGroup(nextId, name(nextId), setOf(win.windowId)))
                nextId++
            } else {
                val keys = scene.windows.associate { it.windowId to it.appKey }
                val index = groups.indexOfFirst { !StageCatalogDropPolicy.duplicate(it, win.appKey, keys) }
                if (index >= 0) {
                    groups[index] = groups[index].copy(windows = groups[index].windows + win.windowId)
                    layouts.remove(groups[index].id)
                }
            }
        }
        if (groups.isEmpty()) groups.add(StageTaskGroup(nextId, name(nextId++), emptySet()))
        val active = saved.activeGroupId?.takeIf { id -> groups.any { it.id == id } } ?: groups.first().id
        val matchedIds = saved.groups.flatMap { it.windows }.map(::key).toSet()
        val hidden = (prior?.hiddenByStage.orEmpty() + scene.windows.filter { it.isMinimized && it.appKey in matchedIds }.map { it.windowId })
            .intersect(scene.windows.map { it.windowId }.toSet())
        return StageSlotPlan(StageTaskGroups(groups, active, hidden, nextId), layouts)
    }
}
