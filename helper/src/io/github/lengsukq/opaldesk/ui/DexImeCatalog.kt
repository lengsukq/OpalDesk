package io.github.lengsukq.opaldesk.ui

import android.content.Context
import android.view.inputmethod.InputMethodManager
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol

/** Display-ready entry for an enabled (or previously locked) Android input method. */
data class DexImeOption(
    val id: String,
    val label: String,
    val packageName: String,
    val enabledInSystem: Boolean = true,
    val isBuiltInBridge: Boolean = false,
)

/**
 * Pure JVM-testable helpers for merging system-enumerated IMEs with daemon-reported IME IDs,
 * resolving display labels, and formatting user-facing status badges.
 */
object DexImeCatalog {
    const val BUILT_IN_BRIDGE_LABEL = "OpalDesk 投屏直输通道"

    fun isBuiltInBridgeIme(imeId: String): Boolean =
        imeId.trim() == BridgeProtocol.OPALDESK_BRIDGE_IME_ID

    fun isWeTypeIme(imeId: String): Boolean {
        val pkg = extractPackageName(imeId)
        return pkg == "com.tencent.wetype"
    }

    fun mergeOptions(
        localOptions: List<DexImeOption>,
        daemonEnabledIds: List<String>,
        lockedImeId: String,
        currentSystemImeId: String,
    ): List<DexImeOption> {
        val byId = LinkedHashMap<String, DexImeOption>()
        localOptions.forEach { opt ->
            val id = opt.id.trim()
            if (id.isNotEmpty() && !BridgeProtocol.isManagedOpalImeId(id)) {
                byId[id] = opt.copy(
                    id = id,
                    enabledInSystem = true,
                    isBuiltInBridge = false,
                )
            }
        }
        daemonEnabledIds.forEach { rawId ->
            val id = rawId.trim()
            if (id.isNotEmpty() && !BridgeProtocol.isManagedOpalImeId(id) && !byId.containsKey(id)) {
                byId[id] = DexImeOption(
                    id = id,
                    label = fallbackLabelForImeId(id),
                    packageName = extractPackageName(id),
                    enabledInSystem = true,
                )
            }
        }
        val cleanCur = currentSystemImeId.trim()
        if (cleanCur.isNotEmpty() && !BridgeProtocol.isManagedOpalImeId(cleanCur) && !byId.containsKey(cleanCur)) {
            byId[cleanCur] = DexImeOption(
                id = cleanCur,
                label = fallbackLabelForImeId(cleanCur),
                packageName = extractPackageName(cleanCur),
                enabledInSystem = true,
            )
        }
        val cleanLocked = lockedImeId.trim()
        if (cleanLocked.isNotEmpty() && !BridgeProtocol.isManagedOpalImeId(cleanLocked) && !byId.containsKey(cleanLocked)) {
            byId[cleanLocked] = DexImeOption(
                id = cleanLocked,
                label = fallbackLabelForImeId(cleanLocked),
                packageName = extractPackageName(cleanLocked),
                enabledInSystem = false,
            )
        }
        // Prioritize WeType (微信输入法) at the top of the selectable list.
        return byId.values.sortedByDescending { isWeTypeIme(it.id) }
    }

    fun extractPackageName(imeId: String): String {
        val slash = imeId.indexOf('/')
        return if (slash > 0) imeId.substring(0, slash).trim() else imeId.trim()
    }

    fun fallbackLabelForImeId(imeId: String): String {
        val clean = imeId.trim()
        if (clean.isEmpty()) return "跟随系统"
        if (isBuiltInBridgeIme(clean)) return BUILT_IN_BRIDGE_LABEL
        val pkg = extractPackageName(clean)
        val service = clean.substringAfter('/', "").substringAfterLast('.')
        return if (service.isNotEmpty()) "$service ($pkg)" else pkg
    }

    fun resolveLabel(imeId: String, options: List<DexImeOption>): String {
        val clean = imeId.trim()
        if (clean.isEmpty()) return "跟随系统"
        return options.firstOrNull { it.id == clean }?.label ?: fallbackLabelForImeId(clean)
    }

    fun displayModeTitle(mode: Int): String = when (mode) {
        BridgeProtocol.DexImeDisplayMode.ALWAYS_LOCAL -> "始终窗口内"
        BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST -> "手机屏幕"
        else -> "智能自动"
    }

    fun displayModeDescription(mode: Int): String = when (mode) {
        BridgeProtocol.DexImeDisplayMode.ALWAYS_LOCAL ->
            "本机 DeX 与外接屏一律在应用窗口内原生弹出系统输入法，不回退到手机主屏"
        BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST ->
            "强制将软键盘回退到手机主屏输入（适合手持手机触控板盲打，外屏不弹键盘）"
        else ->
            "外接屏与实体键盘自动在窗口内原生弹出输入法，本机纯触控用全宽键盘，远程投屏用对端输入法"
    }

    fun effectivePolicyBadge(policy: Int): String = when (policy) {
        BridgeProtocol.DisplayImePolicy.LOCAL -> "窗口内原生"
        BridgeProtocol.DisplayImePolicy.HIDE -> "已屏蔽本机弹键盘"
        else -> "回退手机屏"
    }

    fun formatCompactEntrySubtitle(
        displayMode: Int,
        lockedImeId: String,
        options: List<DexImeOption>,
    ): String {
        val modeTitle = displayModeTitle(displayMode)
        if (lockedImeId.isBlank()) {
            return if (displayMode == BridgeProtocol.DexImeDisplayMode.AUTO) {
                "$modeTitle · 推荐微信输入法"
            } else {
                "$modeTitle · 自动输入法"
            }
        }
        val lockedLabel = resolveLabel(lockedImeId, options)
        return if (displayMode == BridgeProtocol.DexImeDisplayMode.AUTO) {
            "锁定 $lockedLabel"
        } else {
            "$modeTitle · 锁定 $lockedLabel"
        }
    }

    fun hardKbdModeToIndex(mode: Int): Int = when (mode) {
        BridgeProtocol.HardKbdSoftIme.HIDE -> 1
        BridgeProtocol.HardKbdSoftIme.SHOW -> 2
        else -> 0
    }

    fun indexToHardKbdMode(index: Int): Int = when (index) {
        1 -> BridgeProtocol.HardKbdSoftIme.HIDE
        2 -> BridgeProtocol.HardKbdSoftIme.SHOW
        else -> BridgeProtocol.HardKbdSoftIme.SYSTEM
    }

    /** Queries enabled system IMEs with localized labels directly via Android [InputMethodManager]. */
    fun loadLocalEnabledImes(ctx: Context): List<DexImeOption> {
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return emptyList()
        val pm = ctx.packageManager
        val list = try {
            imm.enabledInputMethodList.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        return list.mapNotNull { info ->
            val id = info.id?.trim().orEmpty()
            if (id.isEmpty()) return@mapNotNull null
            val label = try {
                info.loadLabel(pm)?.toString()?.trim().orEmpty()
            } catch (_: Throwable) {
                ""
            }.ifEmpty { fallbackLabelForImeId(id) }
            DexImeOption(
                id = id,
                label = label,
                packageName = info.packageName?.trim().orEmpty().ifEmpty { extractPackageName(id) },
                enabledInSystem = true,
            )
        }
    }
}
