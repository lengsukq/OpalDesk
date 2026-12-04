package io.github.lengsukq.opaldesk.prefs

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class DockSizePreset {
    COMPACT,
    STANDARD,
    LARGE,
}

enum class DockGlassStyle {
    CLEAR,
    BALANCED,
    FROSTED,
}

enum class DockPosition {
    BOTTOM,
    TOP,
    LEFT,
    RIGHT;

    val isVertical: Boolean get() = this == LEFT || this == RIGHT
    val isHorizontal: Boolean get() = this == BOTTOM || this == TOP
}

data class DockCustomizationConfig(
    val sizePreset: DockSizePreset = DockSizePreset.STANDARD,
    val position: DockPosition = DockPosition.BOTTOM,
    val floatingStyle: Boolean = true,
    val autoHide: Boolean = false,
    val autoHideDelaySec: Int = io.github.lengsukq.opaldesk.compositor.DockAppearancePolicy.DEFAULT_AUTO_HIDE_DELAY_SEC,
    val showSearchButton: Boolean = true,
    val showSettingsButton: Boolean = true,
    val showRunningApps: Boolean = true,
    val showRunningDots: Boolean = true,
    val glassStyle: DockGlassStyle = DockGlassStyle.BALANCED,
    val dockWidgetIds: List<String> = emptyList(),
    val orbMode: Boolean = false,
    val orbSnapToEdge: Boolean = true,
    val orbHoverExpand: Boolean = true,
    val orbIdleDim: Boolean = true,
    val orbDockedRight: Boolean = true,
    val orbVerticalFraction: Float = 0.72f,
    val orbOpacity: Float = 0.86f,
) {
    fun toDockScale(): Float = when (sizePreset) {
        DockSizePreset.COMPACT -> 0.84f
        DockSizePreset.STANDARD -> 1.00f
        DockSizePreset.LARGE -> 1.20f
    }

    fun toDockOpacity(): Float = when (glassStyle) {
        DockGlassStyle.CLEAR -> 0.35f
        DockGlassStyle.BALANCED -> 0.65f
        DockGlassStyle.FROSTED -> 0.92f
    }

    fun clampedOrbOpacity(): Float =
        if (orbOpacity.isFinite()) orbOpacity.coerceIn(0.25f, 1.0f) else 0.86f

    fun clampedAutoHideDelaySec(): Int =
        io.github.lengsukq.opaldesk.compositor.DockAppearancePolicy.clampAutoHideDelaySec(autoHideDelaySec)
}

/**
 * SharedPreferences-backed reactive store for DeX bottom Dock customization.
 * Emits live updates through [observe] so the taskbar and preview bar update immediately.
 */
object DockCustomizationStore {
    const val MAX_DOCK_WIDGETS = 6

    private const val PREFS_NAME = "opaldesk_dock_customization_prefs"
    private const val KEY_SIZE_PRESET = "dock_size_preset"
    private const val KEY_POSITION = "dock_position"
    private const val KEY_FLOATING_STYLE = "dock_floating_style"
    private const val KEY_AUTO_HIDE = "dock_auto_hide"
    private const val KEY_AUTO_HIDE_DELAY_SEC = "dock_auto_hide_delay_sec"
    private const val KEY_SHOW_SEARCH = "dock_show_search_button"
    private const val KEY_SHOW_SETTINGS = "dock_show_settings_button"
    private const val KEY_SHOW_RUNNING_APPS = "dock_show_running_apps"
    private const val KEY_SHOW_RUNNING_DOTS = "dock_show_running_dots"
    private const val KEY_GLASS_STYLE = "dock_glass_style"
    private const val KEY_DOCK_WIDGET_IDS = "dock_widget_ids"
    private const val KEY_ORB_MODE = "dock_orb_mode"
    private const val KEY_ORB_SNAP_TO_EDGE = "dock_orb_snap_to_edge"
    private const val KEY_ORB_HOVER_EXPAND = "dock_orb_hover_expand"
    private const val KEY_ORB_IDLE_DIM = "dock_orb_idle_dim"
    private const val KEY_ORB_DOCKED_RIGHT = "dock_orb_docked_right"
    private const val KEY_ORB_VERTICAL_FRACTION = "dock_orb_vertical_fraction"
    private const val KEY_ORB_OPACITY = "dock_orb_opacity"

    private val lock = Any()

    @Volatile
    private var hydrated = false

    private val _stateFlow = MutableStateFlow(DockCustomizationConfig())

    private fun prefs(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun ensureHydrated(context: Context) {
        if (hydrated) return
        synchronized(lock) {
            if (hydrated) return
            _stateFlow.value = readFromPrefs(prefs(context))
            hydrated = true
        }
    }

    fun observe(context: Context): StateFlow<DockCustomizationConfig> {
        ensureHydrated(context)
        return _stateFlow.asStateFlow()
    }

    fun update(
        context: Context,
        transform: (DockCustomizationConfig) -> DockCustomizationConfig,
    ) {
        ensureHydrated(context)
        synchronized(lock) {
            val next = transform(_stateFlow.value)
            if (next == _stateFlow.value) return
            _stateFlow.value = next
            writeToPrefs(prefs(context), next)
        }
    }

    fun updateOrbPosition(
        context: Context,
        dockedRight: Boolean,
        fractionY: Float,
    ) {
        val clampedY = if (fractionY.isFinite()) fractionY.coerceIn(0.10f, 0.90f) else 0.72f
        update(context) { cur ->
            cur.copy(
                orbDockedRight = dockedRight,
                orbVerticalFraction = clampedY,
            )
        }
    }

    /** Position changes are only allowed when Dock is enabled and not in Floating Orb mode. */
    fun canChangePosition(dockVisible: Boolean, orbMode: Boolean): Boolean =
        dockVisible && !orbMode

    /** Top edge Dock is mutually exclusive with the optional Workstation Top Menu Bar. */
    fun isPositionAllowed(position: DockPosition, topBarVisible: Boolean): Boolean =
        !(topBarVisible && position == DockPosition.TOP)

    /**
     * Runtime defensive guard ensuring Top Menu Bar and Top-edge Dock never stack simultaneously,
     * even if restored from legacy preferences.
     */
    fun resolveEffectivePosition(
        position: DockPosition,
        orbMode: Boolean,
        topBarVisible: Boolean,
    ): DockPosition = when {
        orbMode -> DockPosition.BOTTOM
        topBarVisible && position == DockPosition.TOP -> DockPosition.BOTTOM
        else -> position
    }

    /** Updates persisted Dock edge only when allowed by [topBarVisible]; returns true if applied. */
    fun setPositionIfAllowed(
        context: Context,
        position: DockPosition,
        topBarVisible: Boolean,
    ): Boolean {
        if (!isPositionAllowed(position, topBarVisible)) return false
        update(context) { it.copy(position = position) }
        return true
    }

    /**
     * Migrates any persisted [DockPosition.TOP] (including underlying preference while Orb mode is active)
     * back to [DockPosition.BOTTOM] when the Top Menu Bar is enabled. Returns true if migrated.
     */
    fun migrateOffTopIfNeeded(context: Context): Boolean {
        ensureHydrated(context)
        var migrated = false
        update(context) { cur ->
            if (cur.position == DockPosition.TOP) {
                migrated = true
                cur.copy(position = DockPosition.BOTTOM)
            } else {
                cur
            }
        }
        return migrated
    }

    fun toggleDockWidget(context: Context, widgetId: String): Boolean {
        val normalized = widgetId.trim()
        if (normalized.isEmpty()) return false
        var added = false
        update(context) { cur ->
            val next = applyDockWidgetToggle(cur.dockWidgetIds, normalized, MAX_DOCK_WIDGETS)
            added = normalized in next
            cur.copy(dockWidgetIds = next)
        }
        return added
    }

    /** Pure JVM-testable toggle helper enforcing deduplication and max slot count. */
    fun applyDockWidgetToggle(
        currentIds: List<String>,
        widgetId: String,
        maxSlots: Int = MAX_DOCK_WIDGETS,
    ): List<String> {
        val clean = currentIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val target = widgetId.trim()
        if (target.isEmpty()) return clean.take(maxSlots.coerceAtLeast(1))
        if (target in clean) return clean.filterNot { it == target }
        return (clean + target).takeLast(maxSlots.coerceAtLeast(1))
    }

    fun moveDockWidget(context: Context, fromIndex: Int, toIndex: Int) {
        update(context) { cur ->
            cur.copy(dockWidgetIds = applyDockWidgetReorder(cur.dockWidgetIds, fromIndex, toIndex))
        }
    }

    /** Pure JVM-testable reorder helper for drag-to-reorder Dock widget stack. */
    fun applyDockWidgetReorder(
        currentIds: List<String>,
        fromIndex: Int,
        toIndex: Int,
    ): List<String> {
        val clean = currentIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        if (fromIndex !in clean.indices || toIndex !in clean.indices || fromIndex == toIndex) return clean
        val moved = clean.removeAt(fromIndex)
        clean.add(toIndex, moved)
        return clean
    }

    fun reset(context: Context) {
        ensureHydrated(context)
        val defaults = DockCustomizationConfig()
        synchronized(lock) {
            _stateFlow.value = defaults
            writeToPrefs(prefs(context), defaults)
        }
    }

    private fun readFromPrefs(p: SharedPreferences): DockCustomizationConfig {
        val sizeRaw = p.getString(KEY_SIZE_PRESET, DockSizePreset.STANDARD.name)
        val glassRaw = p.getString(KEY_GLASS_STYLE, DockGlassStyle.BALANCED.name)
        val posRaw = p.getString(KEY_POSITION, DockPosition.BOTTOM.name)
        val sizePreset = DockSizePreset.entries.firstOrNull { it.name == sizeRaw }
            ?: DockSizePreset.STANDARD
        val glassStyle = DockGlassStyle.entries.firstOrNull { it.name == glassRaw }
            ?: DockGlassStyle.BALANCED
        val position = DockPosition.entries.firstOrNull { it.name == posRaw }
            ?: DockPosition.BOTTOM
        val rawWidgets = p.getString(KEY_DOCK_WIDGET_IDS, "").orEmpty()
        val dockWidgetIds = rawWidgets
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_DOCK_WIDGETS)
        val rawFraction = p.getFloat(KEY_ORB_VERTICAL_FRACTION, 0.72f)
        val safeFraction = if (rawFraction.isFinite()) rawFraction.coerceIn(0.10f, 0.90f) else 0.72f
        val rawOrbOpacity = p.getFloat(KEY_ORB_OPACITY, 0.86f)
        val safeOrbOpacity = if (rawOrbOpacity.isFinite()) rawOrbOpacity.coerceIn(0.25f, 1.0f) else 0.86f
        return DockCustomizationConfig(
            sizePreset = sizePreset,
            position = position,
            floatingStyle = p.getBoolean(KEY_FLOATING_STYLE, true),
            autoHide = p.getBoolean(KEY_AUTO_HIDE, false),
            autoHideDelaySec = io.github.lengsukq.opaldesk.compositor.DockAppearancePolicy.clampAutoHideDelaySec(
                p.getInt(KEY_AUTO_HIDE_DELAY_SEC, io.github.lengsukq.opaldesk.compositor.DockAppearancePolicy.DEFAULT_AUTO_HIDE_DELAY_SEC),
            ),
            showSearchButton = p.getBoolean(KEY_SHOW_SEARCH, true),
            showSettingsButton = p.getBoolean(KEY_SHOW_SETTINGS, true),
            showRunningApps = p.getBoolean(KEY_SHOW_RUNNING_APPS, true),
            showRunningDots = p.getBoolean(KEY_SHOW_RUNNING_DOTS, true),
            glassStyle = glassStyle,
            dockWidgetIds = dockWidgetIds,
            orbMode = p.getBoolean(KEY_ORB_MODE, false),
            orbSnapToEdge = p.getBoolean(KEY_ORB_SNAP_TO_EDGE, true),
            orbHoverExpand = p.getBoolean(KEY_ORB_HOVER_EXPAND, true),
            orbIdleDim = p.getBoolean(KEY_ORB_IDLE_DIM, true),
            orbDockedRight = p.getBoolean(KEY_ORB_DOCKED_RIGHT, true),
            orbVerticalFraction = safeFraction,
            orbOpacity = safeOrbOpacity,
        )
    }

    private fun writeToPrefs(p: SharedPreferences, config: DockCustomizationConfig) {
        p.edit()
            .putString(KEY_SIZE_PRESET, config.sizePreset.name)
            .putString(KEY_POSITION, config.position.name)
            .putBoolean(KEY_FLOATING_STYLE, config.floatingStyle)
            .putBoolean(KEY_AUTO_HIDE, config.autoHide)
            .putInt(KEY_AUTO_HIDE_DELAY_SEC, config.clampedAutoHideDelaySec())
            .putBoolean(KEY_SHOW_SEARCH, config.showSearchButton)
            .putBoolean(KEY_SHOW_SETTINGS, config.showSettingsButton)
            .putBoolean(KEY_SHOW_RUNNING_APPS, config.showRunningApps)
            .putBoolean(KEY_SHOW_RUNNING_DOTS, config.showRunningDots)
            .putString(KEY_GLASS_STYLE, config.glassStyle.name)
            .putString(KEY_DOCK_WIDGET_IDS, config.dockWidgetIds.distinct().take(MAX_DOCK_WIDGETS).joinToString(","))
            .putBoolean(KEY_ORB_MODE, config.orbMode)
            .putBoolean(KEY_ORB_SNAP_TO_EDGE, config.orbSnapToEdge)
            .putBoolean(KEY_ORB_HOVER_EXPAND, config.orbHoverExpand)
            .putBoolean(KEY_ORB_IDLE_DIM, config.orbIdleDim)
            .putBoolean(KEY_ORB_DOCKED_RIGHT, config.orbDockedRight)
            .putFloat(KEY_ORB_VERTICAL_FRACTION, config.orbVerticalFraction.coerceIn(0.10f, 0.90f))
            .putFloat(KEY_ORB_OPACITY, config.clampedOrbOpacity())
            .apply()
    }
}
