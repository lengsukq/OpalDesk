package io.github.lengsukq.opaldesk.compositor

import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import io.github.lengsukq.opaldesk.settings.DexSettingsCategory

/**
 * Consolidated Compose state holder for transient desktop workspace overlays and menus.
 * Keeping these mutable states in a single @Stable holder avoids 80-parameter lambda captures
 * (which can exceed the 255-register DEX threshold under R8 full-mode optimization).
 */
enum class PopoverAnchorSource {
    DOCK,
    TOP_BAR,
    FULLSCREEN_BAR,
}

@Stable
class WorkspaceUiState(initialSpotlightPulse: Long) {
    var allApps by mutableStateOf<List<InstalledAppEntry>>(emptyList())
    var lastSpotlightTogglePulse by mutableLongStateOf(initialSpotlightPulse)
    var showSpotlight by mutableStateOf(false)
    var desktopDropGrid by mutableStateOf<io.github.lengsukq.opaldesk.widgets.DesktopDropGrid?>(null)
    var showAppDrawer by mutableStateOf(false)
    var showExposeOverview by mutableStateOf(false)
    var showExposeTools by mutableStateOf(false)
    var showWorkstationMenu by mutableStateOf(false)
    var showTilingPopover by mutableStateOf(false)
    var showControlCenter by mutableStateOf(false)
    var controlCenterInitialTab by mutableIntStateOf(0)
    var controlCenterAnchor by mutableStateOf(PopoverAnchorSource.DOCK)
    var notificationCenterAnchor by mutableStateOf(PopoverAnchorSource.DOCK)
    var showDexSettings by mutableStateOf(false)
    var dexSettingsMinimized by mutableStateOf(false)
        private set
    var dexSettingsFocused by mutableStateOf(false)
    val dexSettingsRunning: Boolean get() = showDexSettings || dexSettingsMinimized
    var dexSettingsInitialCategory by mutableStateOf(DexSettingsCategory.APPEARANCE)
    var showDpiPopover by mutableStateOf(false)
    var showResolutionModal by mutableStateOf(false)
    var showImePopover by mutableStateOf(false)
    var showShortcutsPopover by mutableStateOf(false)
    var showFeatureGuide by mutableStateOf(false)
    var showFaqModal by mutableStateOf(false)
    var showNotificationCenter by mutableStateOf(false)
    var showWidgetStore by mutableStateOf(false)
    var isWidgetEditMode by mutableStateOf(false)
    var showExitSlotModal by mutableStateOf(false)
    var savingOnExit by mutableStateOf(false)
    private var appDisplayTarget by mutableStateOf<Pair<String, String>?>(null)
    private var appCropPreviewDp by mutableStateOf<Int?>(null)
    var editingAppDpiTarget: Pair<String, String>?
        get() = appDisplayTarget
        set(value) {
            if (appDisplayTarget != value) appCropPreviewDp = null
            appDisplayTarget = value
        }

    fun previewAppTopCrop(pkg: String, dp: Int) {
        if (appDisplayTarget?.first == pkg) {
            appCropPreviewDp = dp.coerceIn(0, io.github.lengsukq.opaldesk.prefs.ProfileConfigStore.MAX_TOP_CROP_DP)
        }
    }

    fun appTopCropPreviewFor(pkg: String): Int? =
        if (appDisplayTarget?.first == pkg) appCropPreviewDp else null
    var autoRestoredOnce by mutableStateOf(false)
    var contextMenuTarget by mutableStateOf<Triple<String, CompositorWindow?, Offset>?>(null)
    var windowHeaderMenu by mutableStateOf<WindowHeaderMenuRequest?>(null)

    fun openWindowHeaderMenu(request: WindowHeaderMenuRequest) {
        dismissAllPopovers()
        windowHeaderMenu = request
    }
    var guideIconMenuPos by mutableStateOf<Offset?>(null)
    var wallpaperMenuPos by mutableStateOf<Offset?>(null)
    var snapPreviewRect by mutableStateOf<WindowRect?>(null)
    var orbDockCollapsePulse by mutableLongStateOf(0L)
    val dockLastTapMsByPkg = mutableMapOf<String, Long>()

    fun openDexSettings(category: DexSettingsCategory = DexSettingsCategory.APPEARANCE) {
        dismissAllPopovers()
        if (!dexSettingsMinimized || category != DexSettingsCategory.APPEARANCE) {
            dexSettingsInitialCategory = category
        }
        dexSettingsMinimized = false
        dexSettingsFocused = true
        showDexSettings = true
    }

    fun minimizeDexSettings(category: DexSettingsCategory) {
        dexSettingsInitialCategory = category
        dexSettingsMinimized = true
        dexSettingsFocused = false
        showDexSettings = false
    }

    fun closeDexSettings() {
        dexSettingsMinimized = false
        dexSettingsFocused = false
        showDexSettings = false
    }

    fun openExposeOverview(openTools: Boolean = false) {
        dismissAllPopovers()
        showExposeTools = openTools
        showExposeOverview = true
    }

    fun closeExposeOverview() {
        showExposeTools = false
        showExposeOverview = false
        showExposeTools = false
    }

    fun openSpotlightAppMenu(appKey: String, window: CompositorWindow?, anchor: Offset) {
        if (showSpotlight && appKey.isNotBlank()) {
            contextMenuTarget = Triple(appKey, window, anchor)
        }
    }

    fun dismissSpotlightLayer() {
        if (contextMenuTarget != null) contextMenuTarget = null
        else showSpotlight = false
    }

    fun localOverlayNeedsFocus(hasPendingPairing: Boolean): Boolean =
        showSpotlight ||
            showAppDrawer ||
            showExposeOverview ||
            showWorkstationMenu ||
            showTilingPopover ||
            contextMenuTarget != null ||
            guideIconMenuPos != null ||
            wallpaperMenuPos != null ||
            showControlCenter ||
            (showDexSettings && dexSettingsFocused) ||
            showDpiPopover ||
            showResolutionModal ||
            showImePopover ||
            showShortcutsPopover ||
            showFeatureGuide ||
            showFaqModal ||
            showNotificationCenter ||
            showWidgetStore ||
            showExitSlotModal ||
            editingAppDpiTarget != null ||
            windowHeaderMenu != null ||
            hasPendingPairing

    fun hasAnyOpenOverlay(): Boolean =
        showSpotlight ||
            showAppDrawer ||
            showExposeOverview ||
            showWorkstationMenu ||
            showTilingPopover ||
            showControlCenter ||
            showDexSettings ||
            showDpiPopover ||
            showResolutionModal ||
            showImePopover ||
            showShortcutsPopover ||
            showFeatureGuide ||
            showFaqModal ||
            showNotificationCenter ||
            showWidgetStore ||
            isWidgetEditMode ||
            showExitSlotModal ||
            editingAppDpiTarget != null ||
            contextMenuTarget != null ||
            windowHeaderMenu != null ||
            guideIconMenuPos != null ||
            wallpaperMenuPos != null

    fun dismissAnyOpenOverlay(): Boolean {
        // Esc dismisses one layer. An independent settings window stays open behind popovers.
        when {
            savingOnExit && showExitSlotModal -> return true
            editingAppDpiTarget != null -> editingAppDpiTarget = null
            showExitSlotModal -> showExitSlotModal = false
            windowHeaderMenu != null -> windowHeaderMenu = null
            contextMenuTarget != null -> contextMenuTarget = null
            wallpaperMenuPos != null -> wallpaperMenuPos = null
            guideIconMenuPos != null -> guideIconMenuPos = null
            showFaqModal -> showFaqModal = false
            showFeatureGuide -> showFeatureGuide = false
            showWidgetStore -> showWidgetStore = false
            showShortcutsPopover -> showShortcutsPopover = false
            showImePopover -> showImePopover = false
            showResolutionModal -> showResolutionModal = false
            showDpiPopover -> showDpiPopover = false
            showTilingPopover -> showTilingPopover = false
            showWorkstationMenu -> showWorkstationMenu = false
            showNotificationCenter -> showNotificationCenter = false
            showControlCenter -> showControlCenter = false
            showSpotlight -> showSpotlight = false
            showAppDrawer -> showAppDrawer = false
            showExposeOverview -> {
                if (showExposeTools) showExposeTools = false
                else showExposeOverview = false
            }
            isWidgetEditMode -> isWidgetEditMode = false
            showDexSettings && dexSettingsFocused -> closeDexSettings()
            else -> return false
        }
        return true
    }

    fun dismissAllPopovers() {
        showSpotlight = false
        showAppDrawer = false
        showExposeOverview = false
        showExposeTools = false
        showWorkstationMenu = false
        showTilingPopover = false
        showControlCenter = false
        showDpiPopover = false
        showResolutionModal = false
        showImePopover = false
        showShortcutsPopover = false
        showFeatureGuide = false
        showFaqModal = false
        showNotificationCenter = false
        showWidgetStore = false
        contextMenuTarget = null
        windowHeaderMenu = null
        guideIconMenuPos = null
        wallpaperMenuPos = null
        orbDockCollapsePulse = SystemClock.uptimeMillis()
    }
}
