package io.github.lengsukq.opaldesk.prefs

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Opt-in package list in the existing AppPrefs store. No collector runs while disabled. */
internal object PerformanceHudPrefs {
    private const val KEY = "performance_hud_apps"
    private val enabled = MutableStateFlow<Set<String>>(emptySet())
    val enabledApps = enabled.asStateFlow()

    fun hydrate(prefs: SharedPreferences) {
        enabled.value = prefs.getStringSet(KEY, emptySet()).orEmpty().toSet()
    }

    @Synchronized
    fun setEnabled(ctx: Context, pkg: String, value: Boolean) {
        val prefs = AppPrefs.sharedPrefs(ctx) ?: return
        val next = prefs.getStringSet(KEY, emptySet()).orEmpty().toMutableSet()
        if (value) {
            if (next.size >= 512 && pkg !in next) return
            next.add(pkg)
        } else next.remove(pkg)
        prefs.edit().putStringSet(KEY, next.toSet()).apply()
        enabled.value = next.toSet()
    }
}
