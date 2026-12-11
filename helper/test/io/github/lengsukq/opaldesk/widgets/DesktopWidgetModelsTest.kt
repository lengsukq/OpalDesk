package io.github.lengsukq.opaldesk.widgets

import io.github.lengsukq.opaldesk.compositor.InstalledAppEntry
import io.github.lengsukq.opaldesk.widgets.renderers.QuickNotesConfig
import io.github.lengsukq.opaldesk.widgets.renderers.TodoChecklistConfig
import io.github.lengsukq.opaldesk.widgets.renderers.TodoItemConfig
import io.github.lengsukq.opaldesk.widgets.renderers.decodeQuickNotesConfig
import io.github.lengsukq.opaldesk.widgets.renderers.decodeTodoChecklistConfig
import io.github.lengsukq.opaldesk.widgets.renderers.encodeQuickNotesConfig
import io.github.lengsukq.opaldesk.widgets.renderers.encodeTodoChecklistConfig
import io.github.lengsukq.opaldesk.widgets.renderers.extractOtpCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopWidgetModelsTest {

    @Test
    fun nativeWidgetSizingHonorsMinimumAndHostGridLimits() {
        assertEquals(Triple(2, 4, 12), NativeWidgetSizePolicy.hostSpans(90, 190, 50f, 12, true))
        assertEquals(Triple(4, 4, 12), NativeWidgetSizePolicy.hostSpans(90, 190, 50f, 12, false))
        assertEquals(Triple(7, 7, 7), NativeWidgetSizePolicy.hostSpans(5000, 9000, 60f, 7, true))
    }

    @Test
    fun nativeHostAllowsExtraHeightEvenWhenProviderDeclaresFixedSize() {
        val fixed = NativeWidgetSizePolicy.hostSpans(48, 60, 84f, 7, false)
        assertEquals(Triple(1, 1, 7), fixed)
        assertEquals(Triple(1, 2, 7), NativeWidgetSizePolicy.hostSpans(74, 80, 84f, 7, true))
        assertEquals(Triple(7, 7, 7), NativeWidgetSizePolicy.hostSpans(5000, 9000, 84f, 7, false))
    }

    @Test
    fun catalogCoversAllBuiltInWidgetTypesOnceWithValidSpansAndBilingualCopy() {
        val registered = DesktopWidgetCatalog.specs.map { it.type }
        assertEquals(DesktopWidgetType.entries.toSet() - DesktopWidgetType.SYSTEM_APP_WIDGET, registered.toSet())
        assertEquals(registered.size, registered.toSet().size)

        for (type in DesktopWidgetType.entries) {
            val spec = DesktopWidgetCatalog.specOf(type)
            assertEquals(type, spec.type)
            assertTrue("titleZh blank for $type", spec.titleZh.isNotBlank())
            assertTrue("titleEn blank for $type", spec.titleEn.isNotBlank())
            assertTrue("subtitleZh blank for $type", spec.subtitleZh.isNotBlank())
            assertTrue("subtitleEn blank for $type", spec.subtitleEn.isNotBlank())

            assertTrue("minColSpan < 1 for $type", spec.minColSpan >= 1)
            assertTrue("minRowSpan < 1 for $type", spec.minRowSpan >= 1)
            assertTrue(
                "colSpan order invalid for $type: ${spec.minColSpan}/${spec.defaultColSpan}/${spec.maxColSpan}",
                spec.minColSpan <= spec.defaultColSpan && spec.defaultColSpan <= spec.maxColSpan,
            )
            assertTrue(
                "rowSpan order invalid for $type: ${spec.minRowSpan}/${spec.defaultRowSpan}/${spec.maxRowSpan}",
                spec.minRowSpan <= spec.defaultRowSpan && spec.defaultRowSpan <= spec.maxRowSpan,
            )
            assertTrue(
                "maxColSpan exceeds grid for $type",
                spec.maxColSpan <= DesktopWidgetGridMath.DEFAULT_GRID_COLS,
            )
            assertTrue(
                "maxRowSpan exceeds grid for $type",
                spec.maxRowSpan <= DesktopWidgetGridMath.DEFAULT_GRID_ROWS,
            )
        }

        assertEquals(DesktopWidgetCatalog.specs, DesktopWidgetCatalog.byCategory(null))
        for (category in DesktopWidgetCategory.entries) {
            val filtered = DesktopWidgetCatalog.byCategory(category)
            assertTrue("Category $category should have at least one widget", filtered.isNotEmpty())
            assertTrue(filtered.all { it.category == category })
        }
    }

    @Test
    fun desktopHubSpecAndDefaultLayoutHaveNoOverlap() {
        val hubSpec = DesktopWidgetCatalog.specOf(DesktopWidgetType.DESKTOP_HUB)
        assertEquals(DesktopWidgetCategory.SYSTEM, hubSpec.category)
        assertEquals(6, hubSpec.defaultColSpan)
        assertEquals(3, hubSpec.defaultRowSpan)
        assertEquals(4, hubSpec.minColSpan)
        assertEquals(2, hubSpec.minRowSpan)
        assertEquals(8, hubSpec.maxColSpan)
        assertEquals(4, hubSpec.maxRowSpan)

        val defaults = DesktopWidgetStore.defaultInstances()
        assertTrue("Default desktop layout should start with 0 widgets", defaults.isEmpty())
        assertTrue(DesktopWidgetGridMath.computePortraitLayout(defaults).isEmpty())
    }

    @Test
    fun emptyDefaultDesktopPlacesShortcutsFromOriginInPortraitAndLandscape() {
        val portraitSlots = DesktopWidgetGridMath.allocateShortcutSlots(
            iconCount = 6,
            occupiedWidgets = DesktopWidgetStore.defaultInstances(),
            gridCols = DesktopWidgetGridMath.PORTRAIT_GRID_COLS,
            gridRows = DesktopWidgetGridMath.PORTRAIT_DEFAULT_GRID_ROWS,
            isPortrait = true,
        )
        assertEquals(
            listOf(0 to 0, 1 to 0, 2 to 0, 3 to 0, 0 to 1, 1 to 1),
            portraitSlots,
        )

        val landscapeSlots = DesktopWidgetGridMath.allocateShortcutSlots(
            iconCount = 9,
            occupiedWidgets = DesktopWidgetStore.defaultInstances(),
            gridCols = DesktopWidgetGridMath.DEFAULT_GRID_COLS,
            gridRows = DesktopWidgetGridMath.DEFAULT_GRID_ROWS,
            isPortrait = false,
        )
        assertEquals(
            listOf(
                0 to 0, 0 to 1, 0 to 2, 0 to 3, 0 to 4, 0 to 5, 0 to 6,
                1 to 0, 1 to 1,
            ),
            landscapeSlots,
        )
    }

    @Test
    fun newWeatherMonitorCalendarAndQuickTilesSpecsMatchExpectedDefaults() {
        val weather = DesktopWidgetCatalog.specOf(DesktopWidgetType.WEATHER_FORECAST)
        assertEquals(DesktopWidgetCategory.INFO, weather.category)
        assertEquals(4, weather.defaultColSpan)
        assertEquals(2, weather.defaultRowSpan)
        assertEquals("实况天气", weather.titleZh)
        assertEquals("Live Weather", weather.titleEn)

        val monitor = DesktopWidgetCatalog.specOf(DesktopWidgetType.SYSTEM_MONITOR)
        assertEquals(DesktopWidgetCategory.SYSTEM, monitor.category)
        assertEquals(4, monitor.defaultColSpan)
        assertEquals(2, monitor.defaultRowSpan)
        assertEquals("性能仪表盘", monitor.titleZh)
        assertEquals("System Monitor", monitor.titleEn)

        val calendar = DesktopWidgetCatalog.specOf(DesktopWidgetType.CALENDAR_MONTH)
        assertEquals(DesktopWidgetCategory.TIME, calendar.category)
        assertEquals(3, calendar.defaultColSpan)
        assertEquals(3, calendar.defaultRowSpan)
        assertEquals("极简月历", calendar.titleZh)
        assertEquals("Calendar", calendar.titleEn)

        val tiles = DesktopWidgetCatalog.specOf(DesktopWidgetType.QUICK_ACTION_TILES)
        assertEquals(DesktopWidgetCategory.SYSTEM, tiles.category)
        assertEquals(2, tiles.defaultColSpan)
        assertEquals(2, tiles.defaultRowSpan)
        assertEquals(2, tiles.minColSpan)
        assertEquals(2, tiles.minRowSpan)
        assertEquals(4, tiles.maxColSpan)
        assertEquals(3, tiles.maxRowSpan)
        assertEquals("快捷方格磁贴", tiles.titleZh)
        assertEquals("Quick Tiles", tiles.titleEn)
    }

    @Test
    fun clampInstanceEnforcesSpecSpansAndGridBounds() {
        val mediaSpec = DesktopWidgetCatalog.specOf(DesktopWidgetType.MEDIA_PLAYER)
        val underflow = DesktopWidgetGridMath.clampInstance(
            DesktopWidgetInstance(
                id = "w1",
                type = DesktopWidgetType.MEDIA_PLAYER,
                col = -3,
                row = -2,
                colSpan = 1,
                rowSpan = 1,
            ),
        )
        assertEquals(0, underflow.col)
        assertEquals(0, underflow.row)
        assertEquals(mediaSpec.minColSpan, underflow.colSpan)
        assertEquals(mediaSpec.minRowSpan, underflow.rowSpan)

        val overflow = DesktopWidgetGridMath.clampInstance(
            DesktopWidgetInstance(
                id = "w2",
                type = DesktopWidgetType.MEDIA_PLAYER,
                col = 99,
                row = 99,
                colSpan = 20,
                rowSpan = 20,
            ),
        )
        assertEquals(mediaSpec.maxColSpan, overflow.colSpan)
        assertEquals(mediaSpec.maxRowSpan, overflow.rowSpan)
        assertEquals(DesktopWidgetGridMath.DEFAULT_GRID_COLS - mediaSpec.maxColSpan, overflow.col)
        assertEquals(DesktopWidgetGridMath.DEFAULT_GRID_ROWS - mediaSpec.maxRowSpan, overflow.row)
    }

    @Test
    fun snapToGridRoundsAndClampsSafely() {
        assertEquals(
            3 to 2,
            DesktopWidgetGridMath.snapToGrid(
                pixelX = 260f,
                pixelY = 175f,
                cellWidthPx = 100f,
                cellHeightPx = 100f,
                colSpan = 4,
                rowSpan = 2,
            ),
        )
        assertEquals(
            0 to 0,
            DesktopWidgetGridMath.snapToGrid(
                pixelX = -120f,
                pixelY = -50f,
                cellWidthPx = 100f,
                cellHeightPx = 100f,
                colSpan = 4,
                rowSpan = 2,
            ),
        )
        assertEquals(
            8 to 5,
            DesktopWidgetGridMath.snapToGrid(
                pixelX = 5000f,
                pixelY = 5000f,
                cellWidthPx = 100f,
                cellHeightPx = 100f,
                colSpan = 4,
                rowSpan = 2,
            ),
        )
        assertEquals(
            0 to 0,
            DesktopWidgetGridMath.snapToGrid(
                pixelX = 300f,
                pixelY = 300f,
                cellWidthPx = 0f,
                cellHeightPx = -10f,
                colSpan = 4,
                rowSpan = 2,
            ),
        )
    }

    @Test
    fun computeSizeClassMatchesCompactMediumExpandedThresholds() {
        assertEquals(WidgetSizeClass.COMPACT, DesktopWidgetGridMath.computeSizeClass(2, 2))
        assertEquals(WidgetSizeClass.COMPACT, DesktopWidgetGridMath.computeSizeClass(2, 4))
        assertEquals(WidgetSizeClass.COMPACT, DesktopWidgetGridMath.computeSizeClass(5, 1))

        assertEquals(WidgetSizeClass.MEDIUM, DesktopWidgetGridMath.computeSizeClass(3, 2))
        assertEquals(WidgetSizeClass.MEDIUM, DesktopWidgetGridMath.computeSizeClass(4, 2))
        assertEquals(WidgetSizeClass.MEDIUM, DesktopWidgetGridMath.computeSizeClass(3, 3))

        assertEquals(WidgetSizeClass.EXPANDED, DesktopWidgetGridMath.computeSizeClass(4, 3))
        assertEquals(WidgetSizeClass.EXPANDED, DesktopWidgetGridMath.computeSizeClass(6, 2))
        assertEquals(WidgetSizeClass.EXPANDED, DesktopWidgetGridMath.computeSizeClass(6, 4))
    }

    @Test
    fun findNextAvailableSlotAvoidsOccupiedRegionsAndPrefersNonZeroColumn() {
        // Empty grid leaves column 0 free for desktop shortcuts when space allows
        assertEquals(1 to 0, DesktopWidgetGridMath.findNextAvailableSlot(emptyList(), 4, 2))

        val existing = listOf(
            DesktopWidgetInstance("a", DesktopWidgetType.CLOCK_TIMER, col = 1, row = 0, colSpan = 4, rowSpan = 2),
            DesktopWidgetInstance("b", DesktopWidgetType.MEDIA_PLAYER, col = 5, row = 0, colSpan = 4, rowSpan = 2),
        )
        val nextSlot = DesktopWidgetGridMath.findNextAvailableSlot(existing, 4, 2)
        // Columns 1..8 on rows 0..1 are occupied; col 9..12 overflows 12 cols, so wraps to row 2, col 1
        assertEquals(1 to 2, nextSlot)
        assertFalse(overlapsAny(existing, nextSlot.first, nextSlot.second, 4, 2))

        // When all cells are occupied, grow below the existing desktop.
        val full = listOf(
            DesktopWidgetInstance("full", DesktopWidgetType.QUICK_NOTES, col = 0, row = 0, colSpan = 12, rowSpan = 7),
        )
        assertEquals(0 to 7, DesktopWidgetGridMath.findNextAvailableSlot(full, 4, 2))
    }

    @Test
    fun serializeAndDeserializeInstancesPreservesEscapedAndMultilineConfigJson() {
        val noteConfig = encodeQuickNotesConfig(
            QuickNotesConfig(
                noteText = "Line 1: \"Quoted\" & C:\\Users\\Opal\nLine 2:\tTab & 中文便签",
                tintIndex = 2,
            ),
        )
        val todoConfig = encodeTodoChecklistConfig(
            TodoChecklistConfig(
                items = listOf(
                    TodoItemConfig("t1", "Review \"PR #42\" \\ build", done = true),
                    TodoItemConfig("t2", "Ship v1.0\nwith tests", done = false),
                ),
            ),
        )
        val original = listOf(
            DesktopWidgetInstance(
                id = "note-1",
                type = DesktopWidgetType.QUICK_NOTES,
                col = 1,
                row = 0,
                colSpan = 4,
                rowSpan = 3,
                configJson = noteConfig,
            ),
            DesktopWidgetInstance(
                id = "todo-1",
                type = DesktopWidgetType.TODO_CHECKLIST,
                col = 5,
                row = 2,
                colSpan = 4,
                rowSpan = 3,
                configJson = todoConfig,
            ),
        )

        val serialized = DesktopWidgetGridMath.serializeInstances(original)
        val restored = DesktopWidgetGridMath.deserializeInstances(serialized)

        assertEquals(original, restored)
        assertEquals(
            "Line 1: \"Quoted\" & C:\\Users\\Opal\nLine 2:\tTab & 中文便签",
            decodeQuickNotesConfig(restored[0].configJson).noteText,
        )
        assertEquals(2, decodeQuickNotesConfig(restored[0].configJson).tintIndex)
        assertEquals(2, decodeTodoChecklistConfig(restored[1].configJson).items.size)
        assertEquals(emptyList<DesktopWidgetInstance>(), DesktopWidgetGridMath.deserializeInstances(""))
        assertEquals(emptyList<DesktopWidgetInstance>(), DesktopWidgetGridMath.deserializeInstances("not-json"))
    }

    @Test
    fun extractOtpCodeHandlesChineseEnglishAndIgnoresIrrelevantNumbers() {
        // Chinese OTPs (4 to 8 digits, keyword before & after)
        assertEquals("482910", extractOtpCode("【云服务】您的验证码是 482910，5分钟内有效。"))
        assertEquals("9041", extractOtpCode("【某银行】9041 为您的动态码，请勿告知他人。"))
        assertEquals("88776655", extractOtpCode("登录安全码：88776655，切勿泄露"))
        assertEquals("13579", extractOtpCode("本次认证码 13579 用于绑定设备"))

        // English OTPs (4 to 8 digits)
        assertEquals("654321", extractOtpCode("Your verification code is 654321. It expires in 10 minutes."))
        assertEquals("123456", extractOtpCode("123456 is your Google security code"))
        assertEquals("9876", extractOtpCode("Use OTP: 9876 to sign in"))
        assertEquals("44556677", extractOtpCode("Your one-time passcode is 44556677"))

        // Irrelevant numbers should not trigger false positives
        assertNull(extractOtpCode(""))
        assertNull(extractOtpCode("订单号 20261128 已发货，预计明日送达"))
        assertNull(extractOtpCode("明天下午 14:30 在 302 会议室开会"))
        assertNull(extractOtpCode("您本次消费 1280 元，当前余额 5432 元"))
        assertNull(extractOtpCode("2026 年度工作总结文档已同步"))
        assertNull(extractOtpCode("验证码已过期，2026 年请重新获取"))
    }

    @Test
    fun quickNotesAndTodoChecklistConfigsRoundTripCleanly() {
        val noteInput = QuickNotesConfig(
            noteText = "第一行\n第二行 \"引号\" \\反斜杠\t制表符",
            tintIndex = 99,
        )
        val noteDecoded = decodeQuickNotesConfig(encodeQuickNotesConfig(noteInput))
        assertEquals(noteInput.noteText, noteDecoded.noteText)
        assertEquals(3, noteDecoded.tintIndex)
        assertEquals(QuickNotesConfig(), decodeQuickNotesConfig(""))

        val todoInput = TodoChecklistConfig(
            items = listOf(
                TodoItemConfig(id = "item_1", text = "完成 \"单元测试\" & {校验}", done = true),
                TodoItemConfig(id = "item_2", text = "多行任务\n含路径 C:\\temp", done = false),
            ),
        )
        val todoDecoded = decodeTodoChecklistConfig(encodeTodoChecklistConfig(todoInput))
        assertEquals(todoInput, todoDecoded)
        assertEquals(TodoChecklistConfig(), decodeTodoChecklistConfig(""))
    }

    @Test
    fun computePortraitLayoutPacksWideAndSquareWidgetsWithoutOverlapOrMutatingLandscape() {
        val landscape = listOf(
            DesktopWidgetInstance("hub", DesktopWidgetType.DESKTOP_HUB, col = 1, row = 0, colSpan = 6, rowSpan = 3),
            DesktopWidgetInstance("clock", DesktopWidgetType.CLOCK_TIMER, col = 7, row = 0, colSpan = 4, rowSpan = 3),
            DesktopWidgetInstance("todo", DesktopWidgetType.TODO_CHECKLIST, col = 7, row = 3, colSpan = 4, rowSpan = 2),
            DesktopWidgetInstance("notes", DesktopWidgetType.QUICK_NOTES, col = 1, row = 3, colSpan = 4, rowSpan = 3),
            DesktopWidgetInstance("media", DesktopWidgetType.MEDIA_PLAYER, col = 1, row = 5, colSpan = 6, rowSpan = 2),
        )
        val snapshotBefore = landscape.map { it.copy() }

        val portrait = DesktopWidgetGridMath.computePortraitLayout(
            instances = landscape,
            portraitCols = DesktopWidgetGridMath.PORTRAIT_GRID_COLS,
            portraitRows = DesktopWidgetGridMath.PORTRAIT_DEFAULT_GRID_ROWS,
        )

        // Original landscape coordinates remain untouched
        assertEquals(snapshotBefore, landscape)
        assertEquals(landscape.size, portrait.size)

        val byId = portrait.associateBy { it.id }
        assertEquals(4, byId.getValue("hub").colSpan)
        assertEquals(3, byId.getValue("hub").rowSpan)
        assertEquals(4, byId.getValue("clock").colSpan)
        assertEquals(2, byId.getValue("clock").rowSpan)
        assertEquals(4, byId.getValue("media").colSpan)
        assertEquals(2, byId.getValue("media").rowSpan)

        // Text-heavy widgets get full-width, three-row cards on small screens.
        val notes = byId.getValue("notes")
        val todo = byId.getValue("todo")
        assertEquals(4, notes.colSpan)
        assertEquals(3, notes.rowSpan)
        assertEquals(4, todo.colSpan)
        assertEquals(3, todo.rowSpan)
        assertTrue(notes.row != todo.row)
        assertEquals(0, notes.col)
        assertEquals(0, todo.col)

        // All portrait widgets stay within 4 columns and never overlap each other
        for (i in portrait.indices) {
            val a = portrait[i]
            assertTrue("Portrait col out of bounds: $a", a.col >= 0 && a.col + a.colSpan <= 4)
            assertTrue("Portrait row < 0: $a", a.row >= 0)
            for (j in i + 1 until portrait.size) {
                val b = portrait[j]
                assertFalse(
                    "Portrait widgets ${a.id} and ${b.id} overlap",
                    overlapsAny(listOf(a), b.col, b.row, b.colSpan, b.rowSpan),
                )
            }
        }
    }

    @Test
    fun allocateShortcutSlotsPortraitPlacesIconsBelowWidgetsFourPerRowWithZeroOverlap() {
        val sampleWidgets = listOf(
            DesktopWidgetInstance("hub", DesktopWidgetType.DESKTOP_HUB, col = 1, row = 0, colSpan = 6, rowSpan = 3),
            DesktopWidgetInstance("clock", DesktopWidgetType.CLOCK_TIMER, col = 7, row = 0, colSpan = 4, rowSpan = 3),
            DesktopWidgetInstance("media", DesktopWidgetType.MEDIA_PLAYER, col = 1, row = 3, colSpan = 6, rowSpan = 2),
            DesktopWidgetInstance("todo", DesktopWidgetType.TODO_CHECKLIST, col = 7, row = 3, colSpan = 4, rowSpan = 2),
        )
        val portraitWidgets = DesktopWidgetGridMath.computePortraitLayout(sampleWidgets)
        val bottomWidgetRow = portraitWidgets.maxOf { it.row + it.rowSpan }
        val slots = DesktopWidgetGridMath.allocateShortcutSlots(
            iconCount = 6,
            occupiedWidgets = portraitWidgets,
            gridCols = DesktopWidgetGridMath.PORTRAIT_GRID_COLS,
            gridRows = DesktopWidgetGridMath.PORTRAIT_DEFAULT_GRID_ROWS,
            isPortrait = true,
        )

        assertEquals(6, slots.size)
        assertEquals(
            listOf(
                0 to bottomWidgetRow,
                1 to bottomWidgetRow,
                2 to bottomWidgetRow,
                3 to bottomWidgetRow,
                0 to (bottomWidgetRow + 1),
                1 to (bottomWidgetRow + 1),
            ),
            slots,
        )
        assertEquals(slots.size, slots.toSet().size)
        for ((col, row) in slots) {
            assertFalse("Portrait shortcut ($col,$row) overlaps widget", overlapsAny(portraitWidgets, col, row, 1, 1))
        }
    }

    @Test
    fun allocateShortcutSlotsLandscapePrefersFreeLeftColumnAndNeverOverlapsWidgets() {
        val widgets = listOf(
            DesktopWidgetInstance("left_blocker", DesktopWidgetType.CLOCK_TIMER, col = 0, row = 0, colSpan = 2, rowSpan = 2),
            DesktopWidgetInstance("hub", DesktopWidgetType.DESKTOP_HUB, col = 2, row = 0, colSpan = 6, rowSpan = 3),
        )
        val slots = DesktopWidgetGridMath.allocateShortcutSlots(
            iconCount = 10,
            occupiedWidgets = widgets,
            gridCols = DesktopWidgetGridMath.DEFAULT_GRID_COLS,
            gridRows = DesktopWidgetGridMath.DEFAULT_GRID_ROWS,
            isPortrait = false,
        )

        assertEquals(10, slots.size)
        assertEquals(slots.size, slots.toSet().size)
        // Column 0 rows 0..1 are blocked by left_blocker, so first shortcut lands at (0, 2)
        assertEquals(0 to 2, slots.first())
        for ((col, row) in slots) {
            assertTrue(col in 0 until DesktopWidgetGridMath.DEFAULT_GRID_COLS)
            assertTrue(row in 0 until DesktopWidgetGridMath.DEFAULT_GRID_ROWS)
            assertFalse("Landscape shortcut ($col,$row) overlaps widget", overlapsAny(widgets, col, row, 1, 1))
        }

        // Full grid spills cleanly below without overlapping any widget
        val fullWidget = listOf(
            DesktopWidgetInstance("full", DesktopWidgetType.DESKTOP_HUB, col = 0, row = 0, colSpan = 12, rowSpan = 7),
        )
        val spillSlots = DesktopWidgetGridMath.allocateShortcutSlots(
            iconCount = 2,
            occupiedWidgets = fullWidget,
            isPortrait = false,
        )
        assertEquals(listOf(0 to 7, 1 to 7), spillSlots)
    }

    @Test
    fun buildDesktopGridShortcutsPreservesAllUserShortcutsBeyondFifteen() {
        val installed = (1..21).map { idx ->
            InstalledAppEntry(
                pkg = "com.example.app$idx",
                activityClass = "com.example.app$idx.MainActivity",
                label = "App $idx",
            )
        } + InstalledAppEntry(
            pkg = "com.example.notes",
            activityClass = "com.example.notes.NotesActivity",
            label = "笔记",
        )
        val requestedKeys = installed.map { it.appKey } + listOf(
            "com.example.notes", // duplicate should be ignored
            "com.example.uninstalled", // missing app should be ignored
        )

        val withGuide = buildDesktopGridShortcuts(
            showGuideIcon = true,
            allApps = installed,
            desktopAppKeys = requestedKeys,
        )
        assertEquals(24, withGuide.size)
        assertEquals(DesktopGridShortcutItem.BuiltinDexSettings, withGuide[0])
        assertEquals(DesktopGridShortcutItem.BuiltinGuide, withGuide[1])
        val lastWithGuide = withGuide.last() as DesktopGridShortcutItem.App
        assertEquals("com.example.notes", lastWithGuide.entry.pkg)
        assertEquals("笔记", lastWithGuide.entry.label)

        val withoutGuide = buildDesktopGridShortcuts(
            showGuideIcon = false,
            allApps = installed,
            desktopAppKeys = requestedKeys,
        )
        assertEquals(23, withoutGuide.size)
        assertEquals(DesktopGridShortcutItem.BuiltinDexSettings, withoutGuide[0])
        assertFalse(withoutGuide.any { it is DesktopGridShortcutItem.BuiltinGuide })
        assertEquals("com.example.notes", (withoutGuide.last() as DesktopGridShortcutItem.App).entry.pkg)
    }

    @Test
    fun desktopSettingsShortcutCanBeHiddenAndRestored() {
        assertEquals(listOf(DesktopGridShortcutItem.BuiltinGuide), buildDesktopGridShortcuts(true, emptyList(), emptyList(), showDexSettingsIcon = false))
        assertEquals(emptyList<DesktopGridShortcutItem>(), buildDesktopGridShortcuts(false, emptyList(), emptyList(), showDexSettingsIcon = false))
        assertEquals(listOf(DesktopGridShortcutItem.BuiltinDexSettings), buildDesktopGridShortcuts(false, emptyList(), emptyList(), showDexSettingsIcon = true))
    }

    @Test
    fun allocateShortcutSlotsLandscapeHandlesTwentyPlusShortcutsAndOverflowRows() {
        // 24 shortcuts on an empty 12x7 landscape grid fit cleanly without truncation
        val emptyLandscapeSlots = DesktopWidgetGridMath.allocateShortcutSlots(
            iconCount = 24,
            occupiedWidgets = emptyList(),
            gridCols = DesktopWidgetGridMath.DEFAULT_GRID_COLS,
            gridRows = DesktopWidgetGridMath.DEFAULT_GRID_ROWS,
            isPortrait = false,
        )
        assertEquals(24, emptyLandscapeSlots.size)
        assertEquals(24, emptyLandscapeSlots.toSet().size)
        assertTrue(emptyLandscapeSlots.all { (c, r) -> c in 0 until 12 && r in 0 until 7 })

        // Crowded landscape grid: widgets occupy cols 2..11 across all 7 rows (70 cells),
        // leaving 14 free cells in cols 0..1; 24 shortcuts spill 10 items into overflow row 7.
        val crowdedWidgets = listOf(
            DesktopWidgetInstance("w_top", DesktopWidgetType.DESKTOP_HUB, col = 2, row = 0, colSpan = 10, rowSpan = 4),
            DesktopWidgetInstance("w_bot", DesktopWidgetType.CLOCK_TIMER, col = 2, row = 4, colSpan = 10, rowSpan = 3),
        )
        val crowdedSlots = DesktopWidgetGridMath.allocateShortcutSlots(
            iconCount = 24,
            occupiedWidgets = crowdedWidgets,
            gridCols = DesktopWidgetGridMath.DEFAULT_GRID_COLS,
            gridRows = DesktopWidgetGridMath.DEFAULT_GRID_ROWS,
            isPortrait = false,
        )
        assertEquals(24, crowdedSlots.size)
        assertEquals(24, crowdedSlots.toSet().size)
        for ((col, row) in crowdedSlots) {
            assertFalse("Crowded shortcut ($col,$row) overlaps widget", overlapsAny(crowdedWidgets, col, row, 1, 1))
        }
        val overflowSlots = crowdedSlots.filter { (_, row) -> row >= DesktopWidgetGridMath.DEFAULT_GRID_ROWS }
        assertEquals(10, overflowSlots.size)
        assertEquals((0 until 10).map { it to 7 }, overflowSlots)

        // More than 12x7=84 shortcuts spill into row 7 on an empty desktop
        val ninetySlots = DesktopWidgetGridMath.allocateShortcutSlots(
            iconCount = 90,
            occupiedWidgets = emptyList(),
            isPortrait = false,
        )
        assertEquals(90, ninetySlots.size)
        assertEquals(90, ninetySlots.toSet().size)
        assertEquals((0 until 6).map { it to 7 }, ninetySlots.drop(84))
    }

    @Test
    fun physicalSizeClassesAndAdaptiveLayoutUseActualAvailableDp() {
        assertEquals(WidgetSizeClass.COMPACT, DesktopWidgetGridMath.computePhysicalSizeClass(170f, 170f))
        assertEquals(WidgetSizeClass.COMPACT, DesktopWidgetGridMath.computePhysicalSizeClass(400f, 110f))
        assertEquals(WidgetSizeClass.MEDIUM, DesktopWidgetGridMath.computePhysicalSizeClass(280f, 180f))
        assertEquals(WidgetSizeClass.EXPANDED, DesktopWidgetGridMath.computePhysicalSizeClass(360f, 260f))
        assertTrue(DesktopWidgetGridMath.useAdaptiveGrid(390f, 844f))
        assertTrue(DesktopWidgetGridMath.useAdaptiveGrid(844f, 390f))
        assertFalse(DesktopWidgetGridMath.useAdaptiveGrid(1280f, 800f))
    }

    @Test
    fun fullDesktopSpillsAndRoundTripsWithoutOverlap() {
        val original = DesktopWidgetInstance("a", DesktopWidgetType.QUICK_NOTES, 0, 6, 4, 3)
        val restored = DesktopWidgetGridMath.deserializeInstances(DesktopWidgetGridMath.serializeInstances(listOf(original)))
        assertEquals(listOf(original), restored)
        assertFalse(DesktopWidgetGridMath.canPlace(original.copy(id = "b", row = 7), listOf(original)))
        assertTrue(DesktopWidgetGridMath.canPlace(original.copy(id = "b", row = 9), listOf(original)))
    }

    @Test
    fun allTwelveWidgetTypesFitAdaptivePhoneAndTabletGrids() {
        val widgets = DesktopWidgetType.entries.mapIndexed { index, type ->
            val spec = DesktopWidgetCatalog.specOf(type)
            DesktopWidgetInstance("w$index", type, 0, index * 3, spec.defaultColSpan, spec.defaultRowSpan)
        }
        for (cols in listOf(4, 6)) {
            val layout = DesktopWidgetGridMath.computePortraitLayout(widgets, cols)
            assertEquals(widgets.size, layout.size)
            assertTrue(layout.all { it.col >= 0 && it.col + it.colSpan <= cols && it.row >= 0 })
            assertTrue(layout.all { DesktopWidgetGridMath.canPlace(it, layout) })
        }
    }

    @Test
    fun adaptiveResizePersistsAndReflowsWithoutChangingDesktopBounds() {
        val original = DesktopWidgetInstance("a", DesktopWidgetType.CLOCK_TIMER, 2, 0, 4, 2)
        val other = DesktopWidgetInstance("b", DesktopWidgetType.QUICK_NOTES, 6, 0, 4, 3)
        val resized = DesktopWidgetGridMath.withAdaptiveSize(original, 2, 4, 4)
        assertEquals(6, resized.adaptiveWidthUnits)
        assertEquals(4, resized.adaptiveRowSpan)
        assertEquals(original, resized.copy(adaptiveWidthUnits = 0, adaptiveRowSpan = 0))
        val restored = DesktopWidgetGridMath.deserializeInstances(DesktopWidgetGridMath.serializeInstances(listOf(resized, other)))
        assertEquals(listOf(resized, other), restored)
        for ((cols, expectedWidth) in listOf(4 to 2, 6 to 3)) {
            val layout = DesktopWidgetGridMath.computePortraitLayout(restored, cols)
            val widget = layout.first { it.id == "a" }
            assertEquals(expectedWidth, widget.colSpan)
            assertEquals(4, widget.rowSpan)
            assertTrue(layout.all { DesktopWidgetGridMath.canPlace(it, layout) })
        }
    }

    private fun overlapsAny(
        existing: List<DesktopWidgetInstance>,
        col: Int,
        row: Int,
        colSpan: Int,
        rowSpan: Int,
    ): Boolean = existing.any { item ->
        col < item.col + item.colSpan &&
            col + colSpan > item.col &&
            row < item.row + item.rowSpan &&
            row + rowSpan > item.row
    }
}
