package io.github.lengsukq.opaldesk

import android.view.InputDevice
import android.view.KeyEvent
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import io.github.lengsukq.opaldesk.ui.DesktopBackAction
import io.github.lengsukq.opaldesk.ui.GlobalShortcutAction
import io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutCatalog
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkstationKeyImePolicyTest {

    @Test
    fun `recognizes dedicated IME language switch keys`() {
        assertTrue(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_LANGUAGE_SWITCH, 0))
        assertTrue(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_SWITCH_CHARSET, 0))
        assertTrue(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_ZENKAKU_HANKAKU, 0))
        assertTrue(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_KANA, 0))
        assertTrue(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_EISU, 0))
    }

    @Test
    fun `recognizes standard Ctrl Shift Meta plus Space IME switch chords`() {
        assertTrue(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON))
        assertTrue(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_SPACE, KeyEvent.META_SHIFT_ON))
        assertTrue(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_SPACE, KeyEvent.META_META_ON))
    }

    @Test
    fun `does not misclassify plain space or Alt Space or normal letters`() {
        assertFalse(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_SPACE, 0))
        assertFalse(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON))
        assertFalse(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON))
        assertFalse(WorkstationKeyDispatcher.isImeSwitchShortcut(KeyEvent.KEYCODE_ENTER, 0))
    }

    @Test
    fun `distinguishes real physical keyboards from virtual and OpalDesk UHID keyboards`() {
        assertTrue(
            WorkstationKeyDispatcher.isPhysicalKeyboardDevice(
                deviceId = 14,
                name = "Keychron K3 Pro",
                isVirtual = false,
                isExternal = true,
                keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.isPhysicalKeyboardDevice(
                deviceId = -1,
                name = "Virtual",
                isVirtual = true,
                isExternal = false,
                keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.isPhysicalKeyboardDevice(
                deviceId = 19,
                name = "OpalDesk Virtual Keyboard 5",
                isVirtual = false,
                isExternal = true,
                keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
            ),
        )
    }

    @Test
    fun `forwards physical IME switch shortcuts to focused window when host text box and soft IME are inactive`() {
        assertTrue(
            WorkstationKeyDispatcher.shouldForwardImeSwitchToWindow(
                localComposeTextFieldFocused = false,
                hostSoftImeVisible = false,
                isPhysicalKeyEvent = true,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.shouldForwardImeSwitchToWindow(
                localComposeTextFieldFocused = true,
                hostSoftImeVisible = false,
                isPhysicalKeyEvent = true,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.shouldForwardImeSwitchToWindow(
                localComposeTextFieldFocused = false,
                hostSoftImeVisible = true,
                isPhysicalKeyEvent = true,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.shouldForwardImeSwitchToWindow(
                localComposeTextFieldFocused = false,
                hostSoftImeVisible = false,
                isPhysicalKeyEvent = false,
            ),
        )
    }

    @Test
    fun `external presentation avoids focus steal for local window IME and yields for local overlays`() {
        assertTrue(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = 85,
                bridgeImeActive = true,
                localOverlayNeedsFocus = false,
                localTextFieldFocused = false,
                hostSoftImeVisible = false,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = -1,
                bridgeImeActive = true,
                localOverlayNeedsFocus = false,
                localTextFieldFocused = false,
                hostSoftImeVisible = false,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = 85,
                bridgeImeActive = false,
                localOverlayNeedsFocus = false,
                localTextFieldFocused = false,
                hostSoftImeVisible = false,
            ),
        )
        // Must immediately become focusable when App Drawer / Control Center / local search / soft IME opens
        assertFalse(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = 85,
                bridgeImeActive = true,
                localOverlayNeedsFocus = true,
                localTextFieldFocused = false,
                hostSoftImeVisible = false,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = 85,
                bridgeImeActive = true,
                localOverlayNeedsFocus = false,
                localTextFieldFocused = true,
                hostSoftImeVisible = false,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = 85,
                bridgeImeActive = true,
                localOverlayNeedsFocus = false,
                localTextFieldFocused = false,
                hostSoftImeVisible = true,
            ),
        )
    }

    @Test
    fun `resolves all workstation shortcuts when enabled and respects master off switch`() {
        assertEquals(
            GlobalShortcutAction.OpenSpotlight,
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_SPACE,
                metaState = KeyEvent.META_ALT_ON,
                hasFocusedWindow = false,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = emptySet(),
            ),
        )
        assertEquals(
            GlobalShortcutAction.OpenSpotlight,
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_K,
                metaState = KeyEvent.META_CTRL_ON,
                hasFocusedWindow = false,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = emptySet(),
            ),
        )
        assertNull(
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_SPACE,
                metaState = KeyEvent.META_ALT_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = setOf(WorkstationShortcutId.OPEN_SPOTLIGHT.prefKey),
            ),
        )
        assertNull(
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_K,
                metaState = KeyEvent.META_CTRL_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = false,
                globalEnabled = false,
                disabledIds = emptySet(),
            ),
        )
        assertEquals(
            GlobalShortcutAction.SwitchNextWindow,
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_TAB,
                metaState = KeyEvent.META_ALT_ON,
                hasFocusedWindow = false,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = emptySet(),
            ),
        )
        assertEquals(
            GlobalShortcutAction.CloseFocusedWindow,
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_W,
                metaState = KeyEvent.META_CTRL_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = emptySet(),
            ),
        )
        assertEquals(
            GlobalShortcutAction.ToggleFullscreen,
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_ENTER,
                metaState = KeyEvent.META_ALT_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = emptySet(),
            ),
        )
        assertEquals(
            GlobalShortcutAction.ExitFullscreen,
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_ESCAPE,
                metaState = 0,
                hasFocusedWindow = true,
                focusedIsFullscreen = true,
                globalEnabled = true,
                disabledIds = emptySet(),
            ),
        )
        assertNull(
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_ESCAPE,
                metaState = 0,
                hasFocusedWindow = true,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = emptySet(),
            ),
        )
        assertEquals(
            GlobalShortcutAction.ApplyTiling(WindowTilingLayout.SPLIT_4_GRID),
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_G,
                metaState = KeyEvent.META_ALT_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = emptySet(),
            ),
        )

        // Master switch OFF disables every global shortcut so keys flow straight to the focused app.
        assertNull(
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_TAB,
                metaState = KeyEvent.META_ALT_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = true,
                globalEnabled = false,
                disabledIds = emptySet(),
            ),
        )
        assertNull(
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_W,
                metaState = KeyEvent.META_CTRL_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = true,
                globalEnabled = false,
                disabledIds = emptySet(),
            ),
        )
        assertNull(
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_2,
                metaState = KeyEvent.META_ALT_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = true,
                globalEnabled = false,
                disabledIds = emptySet(),
            ),
        )
        assertNull(
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_ESCAPE,
                metaState = 0,
                hasFocusedWindow = true,
                focusedIsFullscreen = true,
                globalEnabled = false,
                disabledIds = emptySet(),
            ),
        )
    }

    @Test
    fun `disabling individual shortcuts keeps other shortcuts active and serializes cleanly`() {
        val disabled = setOf(
            WorkstationShortcutId.CLOSE_WINDOW.prefKey,
            WorkstationShortcutId.WINDOW_TILING.prefKey,
        )
        assertNull(
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_W,
                metaState = KeyEvent.META_CTRL_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = disabled,
            ),
        )
        assertNull(
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_3,
                metaState = KeyEvent.META_ALT_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = disabled,
            ),
        )
        assertEquals(
            GlobalShortcutAction.SwitchNextWindow,
            WorkstationShortcutCatalog.resolveGlobalShortcutAction(
                keyCode = KeyEvent.KEYCODE_TAB,
                metaState = KeyEvent.META_ALT_ON,
                hasFocusedWindow = true,
                focusedIsFullscreen = false,
                globalEnabled = true,
                disabledIds = disabled,
            ),
        )
        assertEquals(12, WorkstationShortcutCatalog.totalGlobalShortcutCount)
        assertEquals(4, WorkstationShortcutCatalog.countActiveGlobalShortcuts(true, disabled))
        assertEquals(0, WorkstationShortcutCatalog.countActiveGlobalShortcuts(false, emptySet()))
        assertTrue(WorkstationShortcutCatalog.hasCustomizations(true, disabled))
        assertFalse(WorkstationShortcutCatalog.hasCustomizations(true, emptySet()))

        val serialized = WorkstationShortcutCatalog.serializeDisabledIds(disabled + "unknown_id")
        assertEquals(disabled, WorkstationShortcutCatalog.parseDisabledIds(serialized))
        assertEquals(emptySet<String>(), WorkstationShortcutCatalog.parseDisabledIds(" , invalid "))
    }

    @Test
    fun `desktop back policy shields pure desktop state and prioritizes overlays then ime then window`() {
        assertEquals(
            DesktopBackAction.DISMISS_OVERLAY,
            WorkstationKeyDispatcher.resolveDesktopBackAction(
                hasLocalOverlay = true,
                hasSoftImeVisible = true,
                hasFocusedLiveWindow = true,
            ),
        )
        assertEquals(
            DesktopBackAction.HIDE_SOFT_IME,
            WorkstationKeyDispatcher.resolveDesktopBackAction(
                hasLocalOverlay = false,
                hasSoftImeVisible = true,
                hasFocusedLiveWindow = true,
            ),
        )
        assertEquals(
            DesktopBackAction.FORWARD_TO_WINDOW,
            WorkstationKeyDispatcher.resolveDesktopBackAction(
                hasLocalOverlay = false,
                hasSoftImeVisible = false,
                hasFocusedLiveWindow = true,
            ),
        )
        assertEquals(
            DesktopBackAction.CONSUME_DESKTOP_NOOP,
            WorkstationKeyDispatcher.resolveDesktopBackAction(
                hasLocalOverlay = false,
                hasSoftImeVisible = false,
                hasFocusedLiveWindow = false,
            ),
        )
    }

    @Test
    fun `custom keyboard bindings keep compositor focusable while shielding IMMS via FLAG_ALT_FOCUSABLE_IM`() {
        val flags = WorkstationKeyDispatcher.resolveCompositorWindowFocusFlags(
            focusedWindowDisplayId = 85,
            windowLocalImeActive = true,
            localOverlayNeedsFocus = false,
            localTextFieldFocused = false,
            hostSoftImeVisible = false,
            hasEnabledKeyBindings = true,
        )
        assertFalse(flags.notFocusable)
        assertTrue(flags.altFocusableIm)
        assertFalse(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = 85,
                bridgeImeActive = true,
                localOverlayNeedsFocus = false,
                localTextFieldFocused = false,
                hostSoftImeVisible = false,
                hasEnabledKeyBindings = true,
            ),
        )
    }

    @Test
    fun `foreground activity windows use FLAG_ALT_FOCUSABLE_IM instead of FLAG_NOT_FOCUSABLE to prevent ANR and IME steal`() {
        val shielded = WorkstationKeyDispatcher.resolveCompositorWindowFocusFlags(
            focusedWindowDisplayId = 85,
            windowLocalImeActive = true,
            localOverlayNeedsFocus = false,
            localTextFieldFocused = false,
            hostSoftImeVisible = false,
            hasEnabledKeyBindings = false,
            isForegroundActivityWindow = true,
        )
        assertFalse(shielded.notFocusable)
        assertTrue(shielded.altFocusableIm)

        // Yields IMMS immediately when a local overlay, Compose text box, or host soft keyboard opens
        val yieldedForOverlay = WorkstationKeyDispatcher.resolveCompositorWindowFocusFlags(
            focusedWindowDisplayId = 85,
            windowLocalImeActive = true,
            localOverlayNeedsFocus = true,
            localTextFieldFocused = false,
            hostSoftImeVisible = false,
            isForegroundActivityWindow = true,
        )
        assertFalse(yieldedForOverlay.notFocusable)
        assertFalse(yieldedForOverlay.altFocusableIm)

        val yieldedForTextField = WorkstationKeyDispatcher.resolveCompositorWindowFocusFlags(
            focusedWindowDisplayId = 85,
            windowLocalImeActive = true,
            localOverlayNeedsFocus = false,
            localTextFieldFocused = true,
            hostSoftImeVisible = false,
            isForegroundActivityWindow = true,
        )
        assertFalse(yieldedForTextField.notFocusable)
        assertFalse(yieldedForTextField.altFocusableIm)

        // When no local window IME is active (e.g. Display 0 touch FALLBACK_DISPLAY), both flags stay clear
        val fallbackMode = WorkstationKeyDispatcher.resolveCompositorWindowFocusFlags(
            focusedWindowDisplayId = 85,
            windowLocalImeActive = false,
            localOverlayNeedsFocus = false,
            localTextFieldFocused = false,
            hostSoftImeVisible = false,
            isForegroundActivityWindow = true,
        )
        assertFalse(fallbackMode.notFocusable)
        assertFalse(fallbackMode.altFocusableIm)

        assertFalse(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = 85,
                bridgeImeActive = true,
                localOverlayNeedsFocus = false,
                localTextFieldFocused = false,
                hostSoftImeVisible = false,
                hasEnabledKeyBindings = false,
                isForegroundActivityWindow = true,
            ),
        )
    }

    @Test
    fun `external presentation stays focusable with IMMS shield for combo keyboard and never sets both flags`() {
        val comboFlags = WorkstationKeyDispatcher.resolveCompositorWindowFocusFlags(
            focusedWindowDisplayId = 85,
            windowLocalImeActive = true,
            localOverlayNeedsFocus = false,
            localTextFieldFocused = false,
            hostSoftImeVisible = false,
            hasEnabledKeyBindings = false,
            isForegroundActivityWindow = false,
            comboKeyboardBoundToOuter = true,
        )
        assertFalse(comboFlags.notFocusable)
        assertTrue(comboFlags.altFocusableIm)

        val plainPresentationFlags = WorkstationKeyDispatcher.resolveCompositorWindowFocusFlags(
            focusedWindowDisplayId = 85,
            windowLocalImeActive = true,
            localOverlayNeedsFocus = false,
            localTextFieldFocused = false,
            hostSoftImeVisible = false,
            hasEnabledKeyBindings = false,
            isForegroundActivityWindow = false,
            comboKeyboardBoundToOuter = false,
        )
        assertTrue(plainPresentationFlags.notFocusable)
        assertFalse(plainPresentationFlags.altFocusableIm)

        var rejectedBoth = false
        try {
            io.github.lengsukq.opaldesk.ui.CompositorWindowFocusFlags(
                notFocusable = true,
                altFocusableIm = true,
            )
        } catch (_: IllegalArgumentException) {
            rejectedBoth = true
        }
        assertTrue(rejectedBoth)

        assertFalse(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = 85,
                bridgeImeActive = true,
                localOverlayNeedsFocus = false,
                localTextFieldFocused = false,
                hostSoftImeVisible = false,
                hasEnabledKeyBindings = false,
                isForegroundActivityWindow = false,
                comboKeyboardBoundToOuter = true,
            ),
        )
        assertTrue(
            WorkstationKeyDispatcher.shouldSetCompositorWindowNotFocusable(
                focusedWindowDisplayId = 85,
                bridgeImeActive = true,
                localOverlayNeedsFocus = false,
                localTextFieldFocused = false,
                hostSoftImeVisible = false,
                hasEnabledKeyBindings = false,
                isForegroundActivityWindow = false,
                comboKeyboardBoundToOuter = false,
            ),
        )
    }

    @Test
    fun `local compose text field focus blocks both ACTION_DOWN and ACTION_UP forwarding to background window`() {
        assertFalse(
            WorkstationKeyDispatcher.shouldForwardKeyEventToFocusedWindow(
                action = KeyEvent.ACTION_DOWN,
                flags = 0,
                keyCode = KeyEvent.KEYCODE_A,
                metaState = 0,
                forwardImeSwitch = false,
                localComposeTextFieldFocused = true,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.shouldForwardKeyEventToFocusedWindow(
                action = KeyEvent.ACTION_UP,
                flags = 0,
                keyCode = KeyEvent.KEYCODE_A,
                metaState = 0,
                forwardImeSwitch = false,
                localComposeTextFieldFocused = true,
            ),
        )
        assertFalse(
            WorkstationKeyDispatcher.shouldForwardKeyEventToFocusedWindow(
                action = KeyEvent.ACTION_UP,
                flags = 0,
                keyCode = KeyEvent.KEYCODE_ENTER,
                metaState = 0,
                forwardImeSwitch = true,
                localComposeTextFieldFocused = true,
            ),
        )
        // Once the search box closes / loses focus, normal physical key forwarding resumes
        assertTrue(
            WorkstationKeyDispatcher.shouldForwardKeyEventToFocusedWindow(
                action = KeyEvent.ACTION_DOWN,
                flags = 0,
                keyCode = KeyEvent.KEYCODE_A,
                metaState = 0,
                forwardImeSwitch = false,
                localComposeTextFieldFocused = false,
            ),
        )
        assertTrue(
            WorkstationKeyDispatcher.shouldForwardKeyEventToFocusedWindow(
                action = KeyEvent.ACTION_UP,
                flags = 0,
                keyCode = KeyEvent.KEYCODE_A,
                metaState = 0,
                forwardImeSwitch = false,
                localComposeTextFieldFocused = false,
            ),
        )
    }
}
