package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.prefs.DockCustomizationStore
import io.github.lengsukq.opaldesk.prefs.DockPosition
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.search.DexCommandCatalog
import io.github.lengsukq.opaldesk.search.DexCommandIds
import io.github.lengsukq.opaldesk.search.DexSpotlightState
import io.github.lengsukq.opaldesk.search.OpalSpotlightEngine
import io.github.lengsukq.opaldesk.settings.DexSettingsCategory
import io.github.lengsukq.opaldesk.settings.filterDexSettingsCategories
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TopMenuBarPolicyTest {

    @Test
    fun effectiveTopBarDpTogglesCleanlyBetweenZeroAnd28Dp() {
        assertEquals(0f, CompositorGeometry.effectiveTopBarDp(false), 0.0001f)
        assertEquals(CompositorGeometry.TOP_BAR_ENABLED_DP, CompositorGeometry.effectiveTopBarDp(true), 0.0001f)
        assertEquals(0f, TopMenuBarPolicy.resolveEffectiveTopBarDp(false), 0.0001f)
        assertEquals(28f, TopMenuBarPolicy.resolveEffectiveTopBarDp(true), 0.0001f)
    }

    @Test
    fun topBarBlocksTopDockAndFallsBackToBottomAtRuntime() {
        // When Top Bar is OFF, all 4 Dock edges are allowed
        for (pos in DockPosition.entries) {
            assertTrue("Expected $pos allowed when Top Bar is OFF", DockCustomizationStore.isPositionAllowed(pos, topBarVisible = false))
            assertEquals(pos, DockCustomizationStore.resolveEffectivePosition(pos, orbMode = false, topBarVisible = false))
        }

        // When Top Bar is ON, TOP Dock is disallowed and falls back to BOTTOM; other 3 edges stay allowed
        assertFalse(DockCustomizationStore.isPositionAllowed(DockPosition.TOP, topBarVisible = true))
        assertTrue(DockCustomizationStore.isPositionAllowed(DockPosition.BOTTOM, topBarVisible = true))
        assertTrue(DockCustomizationStore.isPositionAllowed(DockPosition.LEFT, topBarVisible = true))
        assertTrue(DockCustomizationStore.isPositionAllowed(DockPosition.RIGHT, topBarVisible = true))

        assertEquals(
            DockPosition.BOTTOM,
            DockCustomizationStore.resolveEffectivePosition(DockPosition.TOP, orbMode = false, topBarVisible = true),
        )
        assertEquals(
            DockPosition.LEFT,
            DockCustomizationStore.resolveEffectivePosition(DockPosition.LEFT, orbMode = false, topBarVisible = true),
        )
        assertEquals(
            DockPosition.RIGHT,
            DockCustomizationStore.resolveEffectivePosition(DockPosition.RIGHT, orbMode = false, topBarVisible = true),
        )

        // Floating Orb mode always resolves effective edge to BOTTOM regardless of requested edge
        assertEquals(
            DockPosition.BOTTOM,
            DockCustomizationStore.resolveEffectivePosition(DockPosition.TOP, orbMode = true, topBarVisible = false),
        )
        assertEquals(
            DockPosition.BOTTOM,
            DockCustomizationStore.resolveEffectivePosition(DockPosition.LEFT, orbMode = true, topBarVisible = true),
        )
    }

    @Test
    fun hiddenDockPillAndTopBarFallbackActionsAvoidDuplicateChrome() {
        // Only show bottom-right hidden-dock pill when BOTH Dock and Top Bar are hidden
        assertTrue(TopMenuBarPolicy.shouldShowHiddenDockPill(dockVisible = false, topBarVisible = false))
        assertFalse(TopMenuBarPolicy.shouldShowHiddenDockPill(dockVisible = false, topBarVisible = true))
        assertFalse(TopMenuBarPolicy.shouldShowHiddenDockPill(dockVisible = true, topBarVisible = false))
        assertFalse(TopMenuBarPolicy.shouldShowHiddenDockPill(dockVisible = true, topBarVisible = true))

        // Surface fallback Apps & Exposé chips in Top Bar whenever Dock is hidden or collapsed into Orb mode
        assertTrue(TopMenuBarPolicy.shouldShowDockFallbackActions(dockVisible = false, orbMode = false))
        assertTrue(TopMenuBarPolicy.shouldShowDockFallbackActions(dockVisible = true, orbMode = true))
        assertTrue(TopMenuBarPolicy.shouldShowDockFallbackActions(dockVisible = false, orbMode = true))
        assertFalse(TopMenuBarPolicy.shouldShowDockFallbackActions(dockVisible = true, orbMode = false))
    }

    @Test
    fun controlCenterTabsDeepLinkToMatchingDexSettingsCategories() {
        assertEquals(DexSettingsCategory.APPEARANCE, resolveDexSettingsCategoryForControlTab(0))
        assertEquals(DexSettingsCategory.WINDOWS, resolveDexSettingsCategoryForControlTab(1))
        assertEquals(DexSettingsCategory.DISPLAY_CAST, resolveDexSettingsCategoryForControlTab(2))
        assertEquals(DexSettingsCategory.DOCK, resolveDexSettingsCategoryForControlTab(3))
        assertEquals(DexSettingsCategory.APPEARANCE, resolveDexSettingsCategoryForControlTab(-1))
        assertEquals(DexSettingsCategory.APPEARANCE, resolveDexSettingsCategoryForControlTab(99))
    }

    @Test
    fun dexSettingsAndSpotlightExposeTopBarEntriesInChineseAndEnglish() {
        assertEquals(listOf(DexSettingsCategory.DOCK), filterDexSettingsCategories("顶栏"))
        assertEquals(listOf(DexSettingsCategory.DOCK), filterDexSettingsCategories("顶部栏"))
        assertEquals(listOf(DexSettingsCategory.DOCK), filterDexSettingsCategories("topbar"))
        assertEquals(listOf(DexSettingsCategory.DOCK), filterDexSettingsCategories("menubar"))

        val itemsOff = DexCommandCatalog.buildItems(DexSpotlightState(topBarVisible = false))
        val itemsOn = DexCommandCatalog.buildItems(DexSpotlightState(topBarVisible = true))
        assertEquals("已关闭", itemsOff.first { it.id == DexCommandIds.TOGGLE_TOP_BAR }.badge)
        assertEquals("显示中", itemsOn.first { it.id == DexCommandIds.TOGGLE_TOP_BAR }.badge)

        val zhMatches = OpalSpotlightEngine.search(itemsOff, "顶栏")
        assertTrue(zhMatches.any { it.item.id == DexCommandIds.TOGGLE_TOP_BAR })
        val enMatches = OpalSpotlightEngine.search(itemsOff, "topbar")
        assertTrue(enMatches.any { it.item.id == DexCommandIds.TOGGLE_TOP_BAR })
    }
}
