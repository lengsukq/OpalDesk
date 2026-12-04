package io.github.lengsukq.opaldesk.prefs

import android.content.Context
import io.github.lengsukq.opaldesk.prefs.ProfileConfigCodec.MiniJson
import io.github.lengsukq.opaldesk.prefs.ProfileConfigCodec.arr
import io.github.lengsukq.opaldesk.prefs.ProfileConfigCodec.long
import io.github.lengsukq.opaldesk.prefs.ProfileConfigCodec.str
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * Saved multi-window task workspace preset captured from Mission Control (调度中心),
 * letting users launch and arrange the exact group of apps back into their saved bounds in 1 tap.
 */
data class SavedTaskLayoutPreset(
    val id: String,
    val name: String,
    val createdAtMs: Long,
    val windows: List<SavedLayoutWindow>,
)

internal object TaskLayoutPresetCodec {
    const val MAX_PRESETS = 16
    const val MAX_NAME_LEN = 32
    private val seq = AtomicInteger(1)

    fun buildDefaultPresetName(
        windows: List<SavedLayoutWindow>,
        resolveAppLabel: (pkg: String, userId: Int) -> String,
    ): String {
        val labels = windows
            .sortedByDescending { it.zOrder }
            .map { w ->
                resolveAppLabel(w.pkg, w.userId)
                    .trim()
                    .ifEmpty { w.pkg.substringAfterLast('.').ifEmpty { w.pkg } }
            }
            .distinct()
        return when {
            labels.isEmpty() -> "Workspace"
            labels.size <= 2 -> labels.joinToString(" · ").take(MAX_NAME_LEN)
            else -> "${labels[0]} · ${labels[1]} +${labels.size - 2}".take(MAX_NAME_LEN)
        }
    }

    fun captureFromScene(
        scene: CompositorScene?,
        resolveAppLabel: (pkg: String, userId: Int) -> String,
        customName: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        presetId: String? = null,
    ): SavedTaskLayoutPreset? {
        val captured = ProfileConfigCodec.captureSceneLayoutWindows(scene)
        if (captured.isEmpty()) return null
        val cleanedName = customName?.trim()?.take(MAX_NAME_LEN)?.takeIf { it.isNotEmpty() }
            ?: buildDefaultPresetName(captured, resolveAppLabel)
        val id = presetId?.trim()?.takeIf { it.isNotEmpty() }
            ?: "task_${nowMs}_${seq.getAndIncrement()}"
        return SavedTaskLayoutPreset(
            id = id,
            name = cleanedName,
            createdAtMs = nowMs,
            windows = captured,
        )
    }

    fun addOrPrepend(
        existing: List<SavedTaskLayoutPreset>,
        preset: SavedTaskLayoutPreset,
        maxPresets: Int = MAX_PRESETS,
    ): List<SavedTaskLayoutPreset> =
        (listOf(preset) + existing.filterNot { it.id == preset.id }).take(maxPresets.coerceAtLeast(1))

    fun toJson(presets: List<SavedTaskLayoutPreset>): String = buildString(512) {
        append("{\"version\":1,\"presets\":[")
        presets.forEachIndexed { idx, p ->
            if (idx > 0) append(',')
            append("{\"id\":").append(MiniJson.quote(p.id))
            append(",\"name\":").append(MiniJson.quote(p.name))
            append(",\"createdAtMs\":").append(p.createdAtMs)
            append(",\"windows\":")
            ProfileConfigCodec.appendSavedLayoutJsonArray(this, p.windows)
            append('}')
        }
        append("]}")
    }

    fun fromJson(raw: String?): List<SavedTaskLayoutPreset> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val root = MiniJson.parseObject(raw) ?: return emptyList()
            val arr = root.arr("presets") ?: return emptyList()
            val out = ArrayList<SavedTaskLayoutPreset>(arr.size)
            for (item in arr) {
                val po = item as? Map<*, *> ?: continue
                val id = po.str("id", "").trim()
                if (id.isEmpty()) continue
                val windows = ProfileConfigCodec.parseSavedLayoutJsonArray(po.arr("windows"))
                if (windows.isEmpty()) continue
                val name = po.str("name", "").trim().take(MAX_NAME_LEN)
                    .ifEmpty { buildDefaultPresetName(windows) { pkg, _ -> pkg.substringAfterLast('.') } }
                out.add(
                    SavedTaskLayoutPreset(
                        id = id,
                        name = name,
                        createdAtMs = po.long("createdAtMs", 0L),
                        windows = windows,
                    ),
                )
            }
            out.take(MAX_PRESETS)
        } catch (_: Throwable) {
            emptyList()
        }
    }
}

object TaskLayoutPresetStore {
    private const val STORE_FILE_NAME = "opaldesk_task_layouts_v1.json"
    private val lock = Any()

    @Volatile
    private var hydrated = false

    private val _presetsFlow = MutableStateFlow<List<SavedTaskLayoutPreset>>(emptyList())
    val presetsFlow: StateFlow<List<SavedTaskLayoutPreset>> = _presetsFlow.asStateFlow()

    fun hydrate(ctx: Context?) {
        if (hydrated || ctx == null) return
        synchronized(lock) {
            if (hydrated) return
            val file = File(ctx.applicationContext.filesDir, STORE_FILE_NAME)
            if (file.isFile) {
                val parsed = runCatching {
                    TaskLayoutPresetCodec.fromJson(file.readText(StandardCharsets.UTF_8))
                }.getOrDefault(emptyList())
                _presetsFlow.value = parsed
            }
            hydrated = true
        }
    }

    fun saveCurrentScene(
        ctx: Context?,
        scene: CompositorScene?,
        resolveAppLabel: (pkg: String, userId: Int) -> String,
        customName: String? = null,
    ): SavedTaskLayoutPreset? {
        hydrate(ctx)
        val preset = TaskLayoutPresetCodec.captureFromScene(
            scene = scene,
            resolveAppLabel = resolveAppLabel,
            customName = customName,
        ) ?: return null
        synchronized(lock) {
            val next = TaskLayoutPresetCodec.addOrPrepend(_presetsFlow.value, preset)
            persistLocked(ctx, next)
        }
        return preset
    }

    fun deletePreset(ctx: Context?, presetId: String) {
        hydrate(ctx)
        synchronized(lock) {
            val next = _presetsFlow.value.filterNot { it.id == presetId }
            persistLocked(ctx, next)
        }
    }

    private fun persistLocked(ctx: Context?, next: List<SavedTaskLayoutPreset>) {
        _presetsFlow.value = next
        if (ctx == null) return
        try {
            val dir = ctx.applicationContext.filesDir
            val target = File(dir, STORE_FILE_NAME)
            val tmp = File(dir, "$STORE_FILE_NAME.tmp")
            val encoded = TaskLayoutPresetCodec.toJson(next)
            tmp.writeText(encoded, StandardCharsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(encoded, StandardCharsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
