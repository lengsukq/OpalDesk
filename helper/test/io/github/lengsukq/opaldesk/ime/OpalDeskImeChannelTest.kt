package io.github.lengsukq.opaldesk.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpalDeskImeChannelTest {

    private class FakeConnectionAdapter : ImeConnectionAdapter {
        val log = ArrayList<String>()
        var batchDepth = 0
        var maxBatchDepth = 0
        var failCommit = false

        override fun beginBatchEdit(): Boolean {
            batchDepth++
            if (batchDepth > maxBatchDepth) maxBatchDepth = batchDepth
            log.add("BEGIN_BATCH")
            return true
        }

        override fun endBatchEdit(): Boolean {
            batchDepth--
            log.add("END_BATCH")
            return true
        }

        override fun commitText(text: String, newCursorPosition: Int): Boolean {
            if (failCommit) return false
            log.add("COMMIT:$text@$newCursorPosition")
            return true
        }

        override fun sendEnterKey(): Boolean {
            log.add("ENTER")
            return true
        }
    }

    @Test
    fun `rejects commit when unbound, inactive, or attached to dummy TYPE_NULL window`() {
        val core = OpalDeskImeChannelCore()
        val conn = FakeConnectionAdapter()

        assertFalse(core.commitTextDirect("你好"))

        core.onServiceAttached(conn)
        assertFalse(core.commitTextDirect("你好"))

        // Non-editable window reports inputType=0 and imeOptions=0
        core.onStartInput("com.tencent.mm", inputType = 0, imeOptions = 0, fieldId = 0)
        assertFalse(core.currentEditorSnapshot().acceptingText)
        assertFalse(core.commitTextDirect("你好"))
        assertTrue(conn.log.isEmpty())

        // Terminal emulators (e.g. Termux) set inputType=0 with non-zero imeOptions
        core.onStartInput("com.termux", inputType = 0, imeOptions = 0x02000000, fieldId = 1)
        assertTrue(core.currentEditorSnapshot().acceptingText)
        assertTrue(core.commitTextDirect("ls -la"))
        assertEquals(listOf("COMMIT:ls -la@1"), conn.log)
    }

    @Test
    fun `commits single-line CJK and multi-line text cleanly with single-line vs multi-line handling`() {
        val core = OpalDeskImeChannelCore()
        val conn = FakeConnectionAdapter()
        core.onServiceAttached(conn)

        // Single-line editor: newlines become explicit ENTER key taps inside a batch edit
        core.onStartInput("com.android.chrome", inputType = 0x00000001, imeOptions = 0, fieldId = 2)
        assertTrue(core.commitTextDirect("你好世界"))
        assertEquals(listOf("COMMIT:你好世界@1"), conn.log)

        conn.log.clear()
        assertTrue(core.commitTextDirect("第一行\r\n第二行\n"))
        assertEquals(
            listOf("BEGIN_BATCH", "COMMIT:第一行@1", "ENTER", "COMMIT:第二行@1", "ENTER", "END_BATCH"),
            conn.log,
        )
        assertEquals(0, conn.batchDepth)

        // Multi-line editor: preserves literal '\n' commits inside a batch edit
        conn.log.clear()
        core.onStartInput(
            "com.tencent.mm",
            inputType = 0x00000001 or OpalDeskImeChannelCore.TYPE_TEXT_FLAG_MULTI_LINE,
            imeOptions = 0,
            fieldId = 3,
        )
        assertTrue(core.commitTextDirect("行1\n行2"))
        assertEquals(
            listOf("BEGIN_BATCH", "COMMIT:行1@1", "COMMIT:\n@1", "COMMIT:行2@1", "END_BATCH"),
            conn.log,
        )
    }

    @Test
    fun `enforces self-package loop guard for local commits while permitting remote cast commits`() {
        val core = OpalDeskImeChannelCore()
        val conn = FakeConnectionAdapter()
        core.onServiceAttached(conn)
        core.onStartInput("io.github.lengsukq.opaldesk", inputType = 1, imeOptions = 0, fieldId = 10)

        // Local trackpad / NativeImeBridge path must NOT loop text back into OpalDesk itself
        assertFalse(
            core.commitTextDirect(
                text = "搜索词",
                rejectSelfPackage = true,
                selfPackageName = "io.github.lengsukq.opaldesk",
            ),
        )
        assertTrue(conn.log.isEmpty())

        // Remote cast (Mac/Windows/Web) CAN commit text into OpalDesk's App Drawer search box
        assertTrue(
            core.commitTextDirect(
                text = "微信",
                rejectSelfPackage = false,
                selfPackageName = "io.github.lengsukq.opaldesk",
            ),
        )
        assertEquals(listOf("COMMIT:微信@1"), conn.log)
    }

    @Test
    fun `validates target display and package to prevent cross-session text leak and resets cleanly`() {
        val core = OpalDeskImeChannelCore()
        val conn = FakeConnectionAdapter()
        core.onServiceAttached(conn)
        core.onStartInput("com.tencent.mm", inputType = 1, imeOptions = 4, fieldId = 7, imeDisplayId = 6)

        // Mismatched displayId (desktop on display 5 vs standalone on display 6) must be rejected
        assertFalse(
            core.commitTextDirect(
                text = "wrong target",
                expectedDisplayId = 5,
                expectedPackageName = "com.android.chrome",
            ),
        )
        assertTrue(conn.log.isEmpty())

        // Matching displayId + package commits directly
        assertTrue(
            core.commitTextDirect(
                text = "你好",
                expectedDisplayId = 6,
                expectedPackageName = "com.tencent.mm",
            ),
        )
        assertEquals(listOf("COMMIT:你好@1"), conn.log)

        // Fallback display (imeDisplayId=0) still validates expectedPackageName
        conn.log.clear()
        core.onStartInput("com.tencent.mm", inputType = 1, imeOptions = 0, fieldId = 8, imeDisplayId = 0)
        assertFalse(core.commitTextDirect("blocked", expectedDisplayId = 6, expectedPackageName = "com.android.chrome"))
        assertTrue(core.commitTextDirect("allowed", expectedDisplayId = 6, expectedPackageName = "com.tencent.mm"))
        assertEquals(listOf("COMMIT:allowed@1"), conn.log)

        core.onFinishInput()
        assertFalse(core.currentEditorSnapshot().inputActive)
        assertTrue(core.currentEditorSnapshot().serviceBound)

        core.onServiceDetached(conn)
        assertFalse(core.currentEditorSnapshot().serviceBound)
    }

    @Test
    fun `evaluates Display 0 yield with hostScreenOff and openLiveWindowPkgs plus modality and ASCII direct commit`() {
        assertTrue(
            OpalDeskImeChannelCore.shouldYieldToDisplay0OriginalIme(
                imeDisplayId = 0,
                localDesktopPinned = false,
                acceptingText = true,
                focusedLiveWindowPkg = "com.android.chrome",
                targetPkg = "com.tencent.mm",
            ),
        )
        assertFalse(
            OpalDeskImeChannelCore.shouldYieldToDisplay0OriginalIme(
                imeDisplayId = 42,
                localDesktopPinned = false,
                acceptingText = true,
                focusedLiveWindowPkg = "com.tencent.mm",
                targetPkg = "com.tencent.mm",
            ),
        )
        assertFalse(
            OpalDeskImeChannelCore.shouldYieldToDisplay0OriginalIme(
                imeDisplayId = 0,
                localDesktopPinned = true,
                acceptingText = true,
                focusedLiveWindowPkg = "com.tencent.mm",
                targetPkg = "com.tencent.mm",
            ),
        )
        assertFalse(
            OpalDeskImeChannelCore.shouldYieldToDisplay0OriginalIme(
                imeDisplayId = 0,
                localDesktopPinned = false,
                acceptingText = true,
                focusedLiveWindowPkg = "com.tencent.mm",
                targetPkg = "com.tencent.mm",
            ),
        )
        // Host blacked out: never yield to phone IME on Display 0
        assertFalse(
            OpalDeskImeChannelCore.shouldYieldToDisplay0OriginalIme(
                imeDisplayId = 0,
                localDesktopPinned = false,
                acceptingText = true,
                focusedLiveWindowPkg = "com.android.chrome",
                targetPkg = "com.tencent.mm",
                hostScreenOff = true,
            ),
        )
        // Active standalone cast package in openLiveWindowPkgs must NOT yield to Display 0 phone IME
        assertFalse(
            OpalDeskImeChannelCore.shouldYieldToDisplay0OriginalIme(
                imeDisplayId = 0,
                localDesktopPinned = false,
                acceptingText = true,
                focusedLiveWindowPkg = "com.android.chrome",
                targetPkg = "com.tencent.mm",
                hostScreenOff = false,
                openLiveWindowPkgs = setOf("com.tencent.mm"),
            ),
        )

        // NativeImeBridgeView ASCII commit policy: remote cast commits ASCII atomically, local keeps key synthesis
        assertTrue(io.github.lengsukq.opaldesk.ui.NativeImeBridgeView.shouldCommitSegmentDirectly("hello world", true))
        assertFalse(io.github.lengsukq.opaldesk.ui.NativeImeBridgeView.shouldCommitSegmentDirectly("hello world", false))
        assertTrue(io.github.lengsukq.opaldesk.ui.NativeImeBridgeView.shouldCommitSegmentDirectly("你好", false))

        // Unified modality helper: fresh touch (<5s) shows soft keyboard even with physical keyboard,
        // while keyboard modality or explicit HIDE suppresses it.
        assertTrue(
            OpalDeskImeChannelCore.shouldAutoShowSoftKeyboardForModality(
                physicalKeyboardDetected = true,
                showImeWithHardKeyboardMode = io.github.lengsukq.opaldesk.protocol.BridgeProtocol.HardKbdSoftIme.SYSTEM,
                lastModality = InputModality.TOUCH,
                msSinceLastPointerDown = 3_500L,
            ),
        )
        assertFalse(
            OpalDeskImeChannelCore.shouldAutoShowSoftKeyboardForModality(
                physicalKeyboardDetected = true,
                showImeWithHardKeyboardMode = io.github.lengsukq.opaldesk.protocol.BridgeProtocol.HardKbdSoftIme.SYSTEM,
                lastModality = InputModality.KEYBOARD,
                msSinceLastPointerDown = 100L,
            ),
        )
        assertFalse(
            OpalDeskImeChannelCore.shouldAutoShowSoftKeyboardForModality(
                physicalKeyboardDetected = true,
                showImeWithHardKeyboardMode = io.github.lengsukq.opaldesk.protocol.BridgeProtocol.HardKbdSoftIme.HIDE,
                lastModality = InputModality.TOUCH,
                msSinceLastPointerDown = 100L,
            ),
        )
    }

    @Test
    fun `stale connection adapter cannot clobber rebound IMS editor snapshot`() {
        val core = OpalDeskImeChannelCore()
        val oldConn = FakeConnectionAdapter()
        val newConn = FakeConnectionAdapter()

        core.onServiceAttached(oldConn)
        core.onStartInput("com.tencent.mm", inputType = 1, imeOptions = 0, fieldId = 1, imeDisplayId = 248, expectedAdapter = oldConn)

        // New IMS instance attaches before old instance finishes tearing down
        core.onServiceAttached(newConn)
        core.onStartInput("com.example.piliplus", inputType = 1, imeOptions = 0, fieldId = 2, imeDisplayId = 248, expectedAdapter = newConn)

        // Stale old instance callbacks must be ignored
        core.onFinishInput(expectedAdapter = oldConn)
        core.onServiceDetached(oldConn)

        val snap = core.currentEditorSnapshot()
        assertTrue(snap.serviceBound)
        assertTrue(snap.inputActive)
        assertEquals("com.example.piliplus", snap.packageName)
        assertTrue(core.commitTextDirect("你好", expectedDisplayId = 248, expectedPackageName = "com.example.piliplus"))
        assertEquals(listOf("COMMIT:你好@1"), newConn.log)
        assertTrue(oldConn.log.isEmpty())
    }
}
