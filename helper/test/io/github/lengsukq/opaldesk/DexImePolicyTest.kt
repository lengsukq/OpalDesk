package io.github.lengsukq.opaldesk

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.DexImeStateParser
import io.github.lengsukq.opaldesk.ui.DexImeCatalog
import io.github.lengsukq.opaldesk.ui.DexImeOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexImePolicyTest {

    @Test
    fun `parses daemon system IME runtime JSON cleanly`() {
        val json = """
            {
              "currentImeId":"io.github.lengsukq.opaldesk/.ime.OpalDeskImeService",
              "originalImeId":"com.sohu.inputmethod.sogou/.SogouIME",
              "lockedImeId":"",
              "bridgeImeId":"io.github.lengsukq.opaldesk/.ime.OpalDeskImeService",
              "bridgeImeActive":true,
              "yieldedToDisplay0":false,
              "autoBridgeImeOnCast":true,
              "imeLockApplied":true,
              "hardKbdOverrideApplied":true,
              "dexSessionActive":true,
              "dexImeDisplayMode":1,
              "muteHostImeOnCast":true,
              "showImeWithHardKeyboard":0,
              "effectiveWindowImePolicy":0,
              "physicalKeyboardDetected":true,
              "enabledImeIds":[
                "com.sohu.inputmethod.sogou/.SogouIME",
                "com.google.android.inputmethod.latin/com.google.android.inputmethod.latin.LatinIME"
              ]
            }
        """.trimIndent()

        val state = DexImeStateParser.parse(json)
        assertTrue(state.synced)
        assertEquals(BridgeProtocol.OPALDESK_BRIDGE_IME_ID, state.currentImeId)
        assertEquals("com.sohu.inputmethod.sogou/.SogouIME", state.originalImeId)
        assertEquals(BridgeProtocol.OPALDESK_BRIDGE_IME_ID, state.bridgeImeId)
        assertTrue(state.bridgeImeActive)
        assertFalse(state.yieldedToDisplay0)
        assertTrue(state.autoBridgeImeOnCast)
        assertTrue(state.imeLockApplied)
        assertTrue(state.hardKbdOverrideApplied)
        assertTrue(state.dexSessionActive)
        assertEquals(BridgeProtocol.DexImeDisplayMode.ALWAYS_LOCAL, state.dexImeDisplayMode)
        assertTrue(state.muteHostImeOnCast)
        assertEquals(BridgeProtocol.HardKbdSoftIme.HIDE, state.showImeWithHardKeyboard)
        assertEquals(BridgeProtocol.DisplayImePolicy.LOCAL, state.effectiveWindowImePolicy)
        assertTrue(state.physicalKeyboardDetected)
        assertEquals(2, state.enabledImeIds.size)

        // Handles empty / malformed JSON gracefully
        val empty = DexImeStateParser.parse("")
        assertFalse(empty.synced)
        assertEquals(BridgeProtocol.HardKbdSoftIme.SYSTEM, empty.showImeWithHardKeyboard)
    }

    @Test
    fun `merges local localized IME options excluding built-in cast bridge and prioritizing WeType`() {
        val local = listOf(
            DexImeOption(
                id = "com.tencent.wetype/.plugin.hld.WxHldService",
                label = "微信输入法",
                packageName = "com.tencent.wetype",
            ),
            DexImeOption(
                id = BridgeProtocol.OPALDESK_BRIDGE_IME_ID,
                label = "OpalDesk 投屏直输通道",
                packageName = "io.github.lengsukq.opaldesk",
            ),
        )

        val merged = DexImeCatalog.mergeOptions(
            localOptions = local,
            daemonEnabledIds = listOf(
                "com.tencent.wetype/.plugin.hld.WxHldService",
                "com.google.android.inputmethod.latin/com.google.android.inputmethod.latin.LatinIME",
            ),
            lockedImeId = "com.removed.ime/.OldService",
            currentSystemImeId = BridgeProtocol.OPALDESK_BRIDGE_IME_ID,
        )
        assertEquals(3, merged.size)
        assertTrue(merged.none { BridgeProtocol.isManagedOpalImeId(it.id) })
        assertEquals("微信输入法", merged[0].label)
        assertTrue(DexImeCatalog.isWeTypeIme(merged[0].id))
        assertEquals("com.removed.ime/.OldService", merged[2].id)
        assertFalse(merged[2].enabledInSystem)
    }

    @Test
    fun `formats DeX IME subtitles and maps hard-keyboard soft-IME indices accurately`() {
        val opts = listOf(
            DexImeOption("com.tencent.wetype/.plugin.hld.WxHldService", "微信输入法", "com.tencent.wetype"),
        )
        assertEquals("智能自动", DexImeCatalog.displayModeTitle(BridgeProtocol.DexImeDisplayMode.AUTO))
        assertEquals("始终窗口内", DexImeCatalog.displayModeTitle(BridgeProtocol.DexImeDisplayMode.ALWAYS_LOCAL))
        assertEquals("手机屏幕", DexImeCatalog.displayModeTitle(BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST))
        assertEquals("窗口内原生", DexImeCatalog.effectivePolicyBadge(BridgeProtocol.DisplayImePolicy.LOCAL))
        assertEquals("回退手机屏", DexImeCatalog.effectivePolicyBadge(BridgeProtocol.DisplayImePolicy.FALLBACK_DISPLAY))

        assertEquals(
            "始终窗口内 · 锁定 微信输入法",
            DexImeCatalog.formatCompactEntrySubtitle(
                BridgeProtocol.DexImeDisplayMode.ALWAYS_LOCAL,
                "com.tencent.wetype/.plugin.hld.WxHldService",
                opts,
            ),
        )
        assertEquals(
            "锁定 微信输入法",
            DexImeCatalog.formatCompactEntrySubtitle(
                BridgeProtocol.DexImeDisplayMode.AUTO,
                "com.tencent.wetype/.plugin.hld.WxHldService",
                opts,
            ),
        )
        assertEquals(
            "智能自动 · 推荐微信输入法",
            DexImeCatalog.formatCompactEntrySubtitle(
                BridgeProtocol.DexImeDisplayMode.AUTO,
                "",
                opts,
            ),
        )
        assertEquals(
            "手机屏幕 · 自动输入法",
            DexImeCatalog.formatCompactEntrySubtitle(
                BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST,
                "",
                opts,
            ),
        )

        assertEquals(0, DexImeCatalog.hardKbdModeToIndex(BridgeProtocol.HardKbdSoftIme.SYSTEM))
        assertEquals(1, DexImeCatalog.hardKbdModeToIndex(BridgeProtocol.HardKbdSoftIme.HIDE))
        assertEquals(2, DexImeCatalog.hardKbdModeToIndex(BridgeProtocol.HardKbdSoftIme.SHOW))
        assertEquals(BridgeProtocol.HardKbdSoftIme.SYSTEM, DexImeCatalog.indexToHardKbdMode(0))
        assertEquals(BridgeProtocol.HardKbdSoftIme.HIDE, DexImeCatalog.indexToHardKbdMode(1))
        assertEquals(BridgeProtocol.HardKbdSoftIme.SHOW, DexImeCatalog.indexToHardKbdMode(2))
    }
}
