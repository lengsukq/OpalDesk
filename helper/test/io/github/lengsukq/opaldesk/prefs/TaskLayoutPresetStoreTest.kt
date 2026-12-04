package io.github.lengsukq.opaldesk.prefs

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskLayoutPresetStoreTest {

    @Test
    fun `captures current windows with normalized bounds and round-trips json`() {
        val scene = CompositorScene(
            canvasWidth = 2000,
            canvasHeight = 1000,
            windows = listOf(
                CompositorWindow(
                    windowId = 1,
                    displayId = 10,
                    taskId = 101,
                    pkg = "tv.danmaku.bili",
                    activityClass = ".MainActivity",
                    title = "哔哩哔哩",
                    profileName = "Desktop",
                    profileCode = BridgeProtocol.Profile.DESKTOP,
                    presentation = BridgeProtocol.Presentation.FLOATING,
                    state = BridgeProtocol.WinState.LIVE,
                    focused = false,
                    zOrder = 2,
                    frame = WindowRect(0, 32, 1000, 932),
                    contentWidth = 1000,
                    contentHeight = 900,
                    contentDpi = 240,
                    snapshotVersion = 1L,
                    hasSnapshot = false,
                    userId = 0,
                ),
                CompositorWindow(
                    windowId = 2,
                    displayId = 11,
                    taskId = 102,
                    pkg = "com.tencent.mm",
                    activityClass = ".ui.LauncherUI",
                    title = "微信",
                    profileName = "Portrait",
                    profileCode = BridgeProtocol.Profile.PORTRAIT,
                    presentation = BridgeProtocol.Presentation.FULLSCREEN,
                    state = BridgeProtocol.WinState.MINIMIZED,
                    focused = true,
                    zOrder = 5,
                    frame = WindowRect(1000, 32, 2000, 932),
                    contentWidth = 1000,
                    contentHeight = 900,
                    contentDpi = 300,
                    snapshotVersion = 2L,
                    hasSnapshot = true,
                    userId = 999,
                ),
            ),
        )

        val preset = TaskLayoutPresetCodec.captureFromScene(
            scene = scene,
            resolveAppLabel = { pkg, userId ->
                when {
                    pkg == "tv.danmaku.bili" -> "bilibili"
                    pkg == "com.tencent.mm" && userId == 999 -> "微信 (分身)"
                    else -> pkg
                }
            },
            nowMs = 1796172642694L,
            presetId = "task_test_1",
        )
        assertNotNull(preset)
        preset!!
        assertEquals("微信 (分身) · bilibili", preset.name)
        assertEquals(2, preset.windows.size)
        // Stored in ascending zOrder so restoration stacks windows identically
        assertEquals("tv.danmaku.bili", preset.windows[0].pkg)
        assertEquals(0.5f, preset.windows[0].rightRatio, 0.001f)
        assertEquals("com.tencent.mm", preset.windows[1].pkg)
        assertEquals(BridgeProtocol.Presentation.FLOATING, preset.windows[1].presentation)
        assertTrue(preset.windows[1].minimized)
        assertEquals(999, preset.windows[1].userId)

        val encoded = TaskLayoutPresetCodec.toJson(listOf(preset))
        val decoded = TaskLayoutPresetCodec.fromJson(encoded)
        assertEquals(1, decoded.size)
        val restored = decoded[0]
        assertEquals(preset.id, restored.id)
        assertEquals(preset.name, restored.name)
        assertEquals(2, restored.windows.size)
        assertEquals(0.5f, restored.windows[0].rightRatio, 0.001f)
        assertEquals(999, restored.windows[1].userId)
        assertTrue(restored.windows[1].minimized)
    }

    @Test
    fun `empty scene returns null and prepending caps maximum saved presets`() {
        assertNull(
            TaskLayoutPresetCodec.captureFromScene(
                scene = CompositorScene(canvasWidth = 1920, canvasHeight = 1080, windows = emptyList()),
                resolveAppLabel = { pkg, _ -> pkg },
            ),
        )

        val baseWin = listOf(SavedLayoutWindow(pkg = "com.example.app"))
        var list = emptyList<SavedTaskLayoutPreset>()
        for (i in 1..20) {
            list = TaskLayoutPresetCodec.addOrPrepend(
                list,
                SavedTaskLayoutPreset(
                    id = "id_$i",
                    name = "Preset $i",
                    createdAtMs = i.toLong(),
                    windows = baseWin,
                ),
            )
        }
        assertEquals(TaskLayoutPresetCodec.MAX_PRESETS, list.size)
        assertEquals("id_20", list.first().id)
        assertEquals("id_5", list.last().id)
    }
}
