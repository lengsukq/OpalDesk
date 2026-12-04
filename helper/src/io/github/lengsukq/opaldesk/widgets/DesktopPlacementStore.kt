package io.github.lengsukq.opaldesk.widgets

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import kotlin.math.roundToInt

/** Independent placement overrides for each workspace profile and grid width. */
internal object DesktopPlacementStore {
    private const val PREFS = "opaldesk_desktop_placements"
    private val flows = mutableMapOf<String, MutableStateFlow<Map<String, Pair<Int, Int>>>>()
    private fun key(slot: Int, cols: Int) = "slot_${slot}_cols_$cols"

    @Synchronized
    fun observe(context: Context, slot: Int, cols: Int): MutableStateFlow<Map<String, Pair<Int, Int>>> =
        flows.getOrPut(key(slot, cols)) {
            val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key(slot, cols), "{}")
            val json = runCatching { JSONObject(raw.orEmpty()) }.getOrDefault(JSONObject())
            MutableStateFlow(json.keys().asSequence().mapNotNull { k ->
                json.optJSONArray(k)?.let { a -> k to (a.optInt(0).coerceIn(0, cols - 1) to a.optInt(1).coerceIn(0, 500)) }
            }.toMap())
        }

    @Synchronized
    fun place(context: Context, slot: Int, cols: Int, itemKey: String, col: Int, row: Int) {
        val flow = observe(context, slot, cols)
        // Newest explicit placement takes priority when two preferred cells collide.
        val next = linkedMapOf(itemKey to (col.coerceIn(0, cols - 1) to row.coerceIn(0, 500)))
        flow.value.forEach { (k, v) -> if (k != itemKey) next[k] = v }
        val json = JSONObject()
        next.forEach { (k, v) -> json.put(k, org.json.JSONArray(listOf(v.first, v.second))) }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key(slot, cols), json.toString()).apply()
        flow.value = next
    }

    @Synchronized
    fun remove(context: Context, slot: Int, itemKey: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prefix = "slot_${slot}_cols_"
        val editor = prefs.edit()
        var dirty = false
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { prefKey ->
            val raw = prefs.getString(prefKey, null) ?: return@forEach
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return@forEach
            if (json.has(itemKey)) {
                json.remove(itemKey)
                editor.putString(prefKey, json.toString())
                dirty = true
            }
        }
        if (dirty) editor.apply()
        flows.filterKeys { it.startsWith(prefix) }.values.forEach { flow ->
            if (itemKey in flow.value) {
                flow.value = flow.value - itemKey
            }
        }
    }

    @Synchronized
    fun reset(context: Context, slot: Int) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prefix = "slot_${slot}_cols_"
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { editor.remove(it) }
        editor.apply()
        flows.filterKeys { it.startsWith(prefix) }.values.forEach { it.value = emptyMap() }
    }
}

data class DesktopDropGrid(val bounds: Rect, val origin: Offset, val cellW: Float, val cellH: Float, val cols: Int, val slot: Int) {
    fun cellAt(position: Offset): Pair<Int, Int> =
        (((position.x - origin.x) / cellW).toInt()).coerceIn(0, cols - 1) to
            (((position.y - origin.y) / cellH).toInt()).coerceIn(0, 500)
    fun cellCenter(position: Offset): Offset {
        val (c, r) = cellAt(position)
        return origin + Offset((c + .5f) * cellW, (r + .5f) * cellH)
    }
}

internal object DesktopPlacementMath {
    fun shortcutSlots(keys: List<String>, widgets: List<DesktopWidgetInstance>, preferred: Map<String, Pair<Int, Int>>, cols: Int, rows: Int, adaptive: Boolean): List<Pair<Int, Int>> {
        val occupied = mutableSetOf<Pair<Int, Int>>()
        widgets.forEach { w -> for (r in w.row until w.row + w.rowSpan) for (c in w.col until w.col + w.colSpan) occupied.add(c to r) }
        val result = mutableMapOf<String, Pair<Int, Int>>()
        fun free(c: Int, r: Int) = c in 0 until cols && r >= 0 && (c to r) !in occupied
        // Prefer the nearest available cell instead of silently overlapping another icon.
        preferred.forEach { (key, pos) ->
            if (key in keys) {
                val (c, r) = pos
                val target = if (free(c,r)) pos else {
                    val maxRow = maxOf(rows, r + 1, (occupied.maxOfOrNull { it.second } ?: 0) + 2)
                    (0..maxRow).asSequence().flatMap { y -> (0 until cols).asSequence().map { x -> x to y } }
                        .filter { free(it.first,it.second) }.minByOrNull { kotlin.math.abs(it.first-c) + kotlin.math.abs(it.second-r) }
                }
                if (target != null) { result[key] = target; occupied.add(target) }
            }
        }
        val startRow = if (adaptive) widgets.maxOfOrNull { it.row + it.rowSpan } ?: 0 else 0
        var spill = startRow
        keys.forEach { key ->
            if (key !in result) {
                val candidates = if (adaptive) (startRow until maxOf(rows,startRow+1)).asSequence().flatMap { r -> (0 until cols).asSequence().map { c -> c to r } }
                else (0 until cols).asSequence().flatMap { c -> (0 until rows).asSequence().map { r -> c to r } }
                var pos = candidates.firstOrNull { free(it.first,it.second) }
                while (pos == null) {
                    pos = (0 until cols).firstOrNull { free(it,spill) }?.let { it to spill }
                    if (pos == null) spill++
                }
                result[key] = pos
                occupied.add(pos)
            }
        }
        return keys.map { result.getValue(it) }
    }
}
