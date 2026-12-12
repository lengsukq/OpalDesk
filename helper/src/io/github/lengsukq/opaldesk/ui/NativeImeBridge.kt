package io.github.lengsukq.opaldesk.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.injectNativeWindowKeyAsync
import io.github.lengsukq.opaldesk.compositor.applyWindowTilingLayout
import io.github.lengsukq.opaldesk.input.InputBindingRule
import io.github.lengsukq.opaldesk.input.InputBindingAction
import io.github.lengsukq.opaldesk.input.LocalInputBindingExecutor
import io.github.lengsukq.opaldesk.input.findMatchingKeyBinding
import io.github.lengsukq.opaldesk.input.normalizeAndroidMetaState
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks whether an in-process Compose text field (such as App Drawer search or Trackpad IME bar)
 * currently holds focus so physical keyboards & remote keystreams never lose Space/Enter/Arrow keys
 * to accidental Compose button focus traversal, yet still type cleanly into OpalDesk search boxes.
 */
object OpalImeFocusTracker {
    private val _localComposeTextFieldFocusedFlow = MutableStateFlow(false)
    val localComposeTextFieldFocusedFlow: StateFlow<Boolean> = _localComposeTextFieldFocusedFlow.asStateFlow()

    @Volatile
    var localComposeTextFieldFocused: Boolean = false
        private set

    fun setLocalTextFieldFocused(
        focused: Boolean,
        hostDisplayId: Int = android.view.Display.DEFAULT_DISPLAY,
    ) {
        if (focused) {
            WorkstationKeyDispatcher.clearAltFocusableImForLocalTextInput(hostDisplayId)
        }
        if (localComposeTextFieldFocused == focused) return
        localComposeTextFieldFocused = focused
        _localComposeTextFieldFocusedFlow.value = focused
        BridgeClient.setLocalTextFieldFocusedOneway(focused, hostDisplayId)
    }
}

enum class DesktopBackAction {
    DISMISS_OVERLAY,
    HIDE_SOFT_IME,
    FORWARD_TO_WINDOW,
    CONSUME_DESKTOP_NOOP,
}

/**
 * Mutually exclusive AOSP window focus flags for compositor/trackpad host windows:
 * - `(false, false)`: focusable and IME-capable (local Spotlight / widget text fields / host soft IME).
 * - `(true, false)`: non-focusable (`FLAG_NOT_FOCUSABLE`) for secondary `Presentation` windows.
 * - `(false, true)`: focusable yet IMMS-transparent (`FLAG_ALT_FOCUSABLE_IM`), making
 *   `WindowManager.LayoutParams.mayUseInputMethod(flags) == false` so clicks/taps never trigger
 *   Android 16 `input_timeout_no_focus` ANRs, never break custom shortcuts/key bindings, and never
 *   steal or dismiss a native `DISPLAY_IME_POLICY_LOCAL` IME running inside `OpalWin-*`.
 *
 * Invariant: `notFocusable` and `altFocusableIm` MUST NEVER both be `true`, because AOSP
 * `mayUseInputMethod()` inverts `(FLAG_NOT_FOCUSABLE | FLAG_ALT_FOCUSABLE_IM)` back to `true`.
 */
data class CompositorWindowFocusFlags(
    val notFocusable: Boolean,
    val altFocusableIm: Boolean,
) {
    init {
        require(!(notFocusable && altFocusableIm)) {
            "FLAG_NOT_FOCUSABLE and FLAG_ALT_FOCUSABLE_IM must be mutually exclusive"
        }
    }
}

/**
 * Shared physical/remote keyboard dispatcher across [io.github.lengsukq.opaldesk.DesktopActivity],
 * [io.github.lengsukq.opaldesk.ExternalDesktopActivity], and
 * [io.github.lengsukq.opaldesk.external.ExternalMonitorPresentation].
 */
object WorkstationKeyDispatcher {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val textCommitExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpalImeTextCommit").apply { isDaemon = true }
    }
    private val shortcutOwners = io.github.lengsukq.opaldesk.input.KeySequenceOwners<Unit>()
    private data class OwnedWindowKey(val window: io.github.lengsukq.opaldesk.protocol.CompositorWindow, val native: Boolean, val blocked: Boolean = false)
    private val windowKeyOwners = io.github.lengsukq.opaldesk.input.KeySequenceOwners<OwnedWindowKey>()
    private val forwardedKeyEvents = io.github.lengsukq.opaldesk.input.WindowKeyEventDeduplicator()
    internal fun clearKeyOwners() {
        shortcutOwners.clear()
        windowKeyOwners.clear()
        forwardedKeyEvents.clear()
    }
    private fun keySequence(event: KeyEvent) =
        io.github.lengsukq.opaldesk.input.KeySequenceId(event.deviceId, event.keyCode, event.scanCode)
    private val _spotlightTogglePulseFlow = MutableStateFlow(0L)
    val spotlightTogglePulseFlow: StateFlow<Long> = _spotlightTogglePulseFlow.asStateFlow()

    @Volatile
    private var activeSpotlightKeyHandler: ((KeyEvent) -> Boolean)? = null

    @Volatile
    private var activeOverlayBackHandler: (() -> Boolean)? = null

    @Volatile
    private var activeOverlayOpenChecker: (() -> Boolean)? = null

    fun setActiveSpotlightKeyHandler(handler: ((KeyEvent) -> Boolean)?) {
        activeSpotlightKeyHandler = handler
    }

    fun clearActiveSpotlightKeyHandler(expected: ((KeyEvent) -> Boolean)?) {
        if (expected == null || activeSpotlightKeyHandler === expected) {
            activeSpotlightKeyHandler = null
        }
    }

    fun setActiveOverlayBackHandlers(
        isOverlayOpen: (() -> Boolean)?,
        dismissOverlay: (() -> Boolean)?,
    ) {
        activeOverlayOpenChecker = isOverlayOpen
        activeOverlayBackHandler = dismissOverlay
    }

    fun clearActiveOverlayBackHandlers(expectedDismiss: (() -> Boolean)?) {
        if (expectedDismiss == null || activeOverlayBackHandler === expectedDismiss) {
            activeOverlayOpenChecker = null
            activeOverlayBackHandler = null
        }
    }

    fun hasActiveLocalOverlay(): Boolean =
        activeSpotlightKeyHandler != null || activeOverlayOpenChecker?.invoke() == true

    fun dismissActiveLocalOverlay(): Boolean {
        if (activeSpotlightKeyHandler?.invoke(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)) == true) {
            return true
        }
        return activeOverlayBackHandler?.invoke() == true
    }

    fun handleActiveSpotlightKeyEvent(event: KeyEvent): Boolean =
        activeSpotlightKeyHandler?.invoke(event) == true

    /**
     * Pure JVM-testable desktop back-button policy:
     * 1) Dismiss any open local overlay/popover (Spotlight, Control Center, App Drawer, etc.),
     * 2) Hide any active soft keyboard,
     * 3) Forward Back to the focused live app window,
     * 4) In pure desktop state, silently consume so external/local desktop never exits accidentally.
     */
    fun resolveDesktopBackAction(
        hasLocalOverlay: Boolean,
        hasSoftImeVisible: Boolean,
        hasFocusedLiveWindow: Boolean,
    ): DesktopBackAction = when {
        hasLocalOverlay -> DesktopBackAction.DISMISS_OVERLAY
        hasSoftImeVisible -> DesktopBackAction.HIDE_SOFT_IME
        hasFocusedLiveWindow -> DesktopBackAction.FORWARD_TO_WINDOW
        else -> DesktopBackAction.CONSUME_DESKTOP_NOOP
    }

    fun handleDesktopBack(
        hostSoftImeVisible: Boolean = false,
        onHideHostSoftIme: (() -> Unit)? = null,
    ): Boolean {
        val focusedLive = BridgeClient.sceneFlow.value.focusedWindow?.takeIf { !it.isMinimized && it.isLive }
        when (resolveDesktopBackAction(
            hasLocalOverlay = hasActiveLocalOverlay(),
            hasSoftImeVisible = hostSoftImeVisible,
            hasFocusedLiveWindow = focusedLive != null,
        )) {
            DesktopBackAction.DISMISS_OVERLAY -> dismissActiveLocalOverlay()
            DesktopBackAction.HIDE_SOFT_IME -> {
                if (hostSoftImeVisible) onHideHostSoftIme?.invoke()
            }
            DesktopBackAction.FORWARD_TO_WINDOW -> focusedLive?.let {
                BridgeClient.sendWindowActionAsync(it.windowId, BridgeProtocol.WinAction.SEND_BACK)
            }
            DesktopBackAction.CONSUME_DESKTOP_NOOP -> Unit
        }
        return true
    }

    fun triggerSpotlightToggle() {
        _spotlightTogglePulseFlow.value = _spotlightTogglePulseFlow.value + 1L
    }

    fun handleGlobalShortcut(event: KeyEvent): Boolean {
        val sequence = keySequence(event)
        if (event.action == KeyEvent.ACTION_UP) {
            return shortcutOwners.finish(sequence) != null || forwardOwnedWindowKey(event)
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        // A held shortcut must not execute a second time or change consumer when focus changes.
        if (event.repeatCount > 0) return shortcutOwners.owner(sequence) != null || forwardOwnedWindowKey(event)
        shortcutOwners.finish(sequence)
        windowKeyOwners.finish(sequence)
        val scene = BridgeClient.sceneFlow.value
        val focused = scene.focusedWindow
        val customRule = findMatchingKeyBinding(
            rules = BridgeClient.inputBindingsFlow.value,
            keyCode = event.keyCode,
            androidMetaState = event.metaState,
        )
        if (customRule != null) {
            val executed = LocalInputBindingExecutor.execute(
                actionId = customRule.actionId,
                targetWindow = focused,
                triggerType = InputBindingRule.TRIGGER_KEY,
                code = event.keyCode,
                metaMask = normalizeAndroidMetaState(event.metaState),
            )
            if (executed) {
                shortcutOwners.remember(sequence, Unit)
                return true
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE &&
            (OpalImeFocusTracker.localComposeTextFieldFocused || hasActiveLocalOverlay())
        ) return false
        val action = WorkstationShortcutCatalog.resolveGlobalShortcutAction(
            keyCode = event.keyCode,
            metaState = event.metaState,
            hasFocusedWindow = focused != null,
            focusedIsFullscreen = focused?.isFullscreen == true,
            globalEnabled = AppPrefs.globalShortcutsEnabledFlow.value,
            disabledIds = AppPrefs.disabledShortcutIdsFlow.value,
        ) ?: return false

        when (action) {
            GlobalShortcutAction.OpenSpotlight -> {
                triggerSpotlightToggle()
            }
            GlobalShortcutAction.SwitchNextWindow -> {
                if (io.github.lengsukq.opaldesk.compositor.WorkspaceStageInputRouter.handle(InputBindingAction.SWITCH_WINDOW, focused?.windowId)) {
                    shortcutOwners.remember(sequence, Unit)
                    return true
                }
                val candidates = scene.windows.filter { !it.isMinimized }
                if (candidates.size >= 2) {
                    val idx = candidates.indexOfFirst { it.focused }
                    val next = candidates[(idx + 1) % candidates.size]
                    BridgeClient.sendWindowActionAsync(next.windowId, BridgeProtocol.WinAction.FOCUS)
                }
            }
            is GlobalShortcutAction.ApplyTiling -> {
                if (io.github.lengsukq.opaldesk.compositor.WorkspaceStageInputRouter.tile(action.layout)) {
                    shortcutOwners.remember(sequence, Unit)
                    return true
                }
                val st = BridgeClient.statusFlow.value
                applyWindowTilingLayout(
                    layout = action.layout,
                    scene = scene,
                    canvasW = st.canvasWidth,
                    canvasH = st.canvasHeight,
                    density = (st.canvasDpi / 160f).coerceIn(0.8f, 3.5f),
                )
            }
            GlobalShortcutAction.CloseFocusedWindow -> {
                if (focused != null) {
                    BridgeClient.sendWindowActionAsync(focused.windowId, BridgeProtocol.WinAction.CLOSE)
                }
            }
            GlobalShortcutAction.ToggleFullscreen,
            GlobalShortcutAction.ExitFullscreen,
            -> {
                if (focused != null) {
                    BridgeClient.sendWindowActionAsync(focused.windowId, BridgeProtocol.WinAction.TOGGLE_FULLSCREEN)
                }
            }
        }
        shortcutOwners.remember(sequence, Unit)
        return true
    }

    /**
     * Pure JVM-testable matcher identifying real physical keyboard devices (Bluetooth / USB / OTG)
     * while rejecting virtual keyboards, soft-keyboard synthetic events (`deviceId <= 0`), and
     * OpalDesk's own kernel UHID keyboards.
     */
    fun isPhysicalKeyboardDevice(
        deviceId: Int,
        name: String?,
        isVirtual: Boolean,
        isExternal: Boolean,
        keyboardType: Int,
    ): Boolean {
        if (deviceId <= 0 || isVirtual) return false
        if (name != null && name.startsWith("OpalDesk Virtual")) return false
        return isExternal || keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
    }

    fun isPhysicalKeyboardEvent(event: KeyEvent): Boolean {
        val devId = event.deviceId
        if (devId <= 0) return false
        val dev = event.device ?: return true
        return isPhysicalKeyboardDevice(
            deviceId = devId,
            name = dev.name,
            isVirtual = dev.isVirtual,
            isExternal = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) dev.isExternal else false,
            keyboardType = dev.keyboardType,
        )
    }

    /**
     * Pure JVM-testable policy deciding whether an IME switch shortcut (`Shift+Space`, `Ctrl+Space`,
     * `KEYCODE_LANGUAGE_SWITCH`, etc.) should be forwarded directly to the focused window's local IME
     * (physical keyboard mode with `DISPLAY_IME_POLICY_LOCAL`) rather than hijacking focus onto the
     * host Activity's soft-keyboard `NativeImeBridgeHost`.
     */
    fun shouldForwardImeSwitchToWindow(
        localComposeTextFieldFocused: Boolean,
        hostSoftImeVisible: Boolean,
        isPhysicalKeyEvent: Boolean,
    ): Boolean = !localComposeTextFieldFocused && !hostSoftImeVisible && isPhysicalKeyEvent

    private val activeAltFocusableWindows = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<android.view.Window, Unit>(),
    )

    /**
     * Unified focus & IMMS-isolation policy across ALL compositor host windows
     * (`ExternalMonitorPresentation`, `DesktopActivity`, `ExternalDesktopActivity`, and Display 0
     * trackpad hosts).
     *
     * Foreground Activity windows (`isForegroundActivityWindow = true`) NEVER set
     * `FLAG_NOT_FOCUSABLE` (preventing Android 14–16 `input_timeout_no_focus` ANRs) and instead
     * use `FLAG_ALT_FOCUSABLE_IM` whenever a managed `OpalWin-*` window holds a local native IME,
     * keeping the host window invisible to IMMS while preserving key/shortcut dispatch.
     */
    fun resolveCompositorWindowFocusFlags(
        focusedWindowDisplayId: Int,
        windowLocalImeActive: Boolean,
        localOverlayNeedsFocus: Boolean,
        localTextFieldFocused: Boolean,
        hostSoftImeVisible: Boolean,
        hasEnabledKeyBindings: Boolean = false,
        isForegroundActivityWindow: Boolean = false,
        comboKeyboardBoundToOuter: Boolean = false,
    ): CompositorWindowFocusFlags {
        if (focusedWindowDisplayId <= 0 ||
            !windowLocalImeActive ||
            localOverlayNeedsFocus ||
            localTextFieldFocused ||
            hostSoftImeVisible
        ) {
            return CompositorWindowFocusFlags(notFocusable = false, altFocusableIm = false)
        }
        if (!isForegroundActivityWindow && !comboKeyboardBoundToOuter && !hasEnabledKeyBindings) {
            return CompositorWindowFocusFlags(notFocusable = true, altFocusableIm = false)
        }
        return CompositorWindowFocusFlags(notFocusable = false, altFocusableIm = true)
    }

    /**
     * Atomically applies [CompositorWindowFocusFlags] to [window] in a single `setFlags` mask
     * update so `FLAG_NOT_FOCUSABLE` and `FLAG_ALT_FOCUSABLE_IM` are never transiently set together.
     */
    fun applyCompositorWindowFocusFlags(
        window: android.view.Window?,
        flags: CompositorWindowFocusFlags,
    ) {
        val win = window ?: return
        val mask = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        val desired = when {
            flags.notFocusable -> android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            flags.altFocusableIm -> android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            else -> 0
        }
        if (flags.altFocusableIm) {
            activeAltFocusableWindows[win] = Unit
        } else {
            activeAltFocusableWindows.remove(win)
        }
        val cur = win.attributes?.flags ?: 0
        if ((cur and mask) != desired) {
            win.setFlags(desired, mask)
        }
    }

    /**
     * Synchronously clears `FLAG_ALT_FOCUSABLE_IM` on host windows matching [hostDisplayId]
     * when a local Compose text field gains focus, eliminating any 1-frame race before IMM opens.
     */
    fun clearAltFocusableImForLocalTextInput(hostDisplayId: Int) {
        val snapshot = synchronized(activeAltFocusableWindows) {
            if (activeAltFocusableWindows.isEmpty()) return
            activeAltFocusableWindows.keys.toList()
        }
        val mask = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        for (win in snapshot) {
            val winDispId = runCatching { win.decorView.display?.displayId }.getOrNull()
            if (winDispId == null || hostDisplayId < 0 || winDispId == hostDisplayId) {
                activeAltFocusableWindows.remove(win)
                val cur = runCatching { win.attributes?.flags ?: 0 }.getOrDefault(0)
                if ((cur and mask) != 0) {
                    runCatching { win.setFlags(0, mask) }
                }
            }
        }
    }

    /** Convenience predicate preserved for callers/tests inspecting `FLAG_NOT_FOCUSABLE` specifically. */
    fun shouldSetCompositorWindowNotFocusable(
        focusedWindowDisplayId: Int,
        bridgeImeActive: Boolean,
        localOverlayNeedsFocus: Boolean,
        localTextFieldFocused: Boolean,
        hostSoftImeVisible: Boolean,
        hasEnabledKeyBindings: Boolean = false,
        isForegroundActivityWindow: Boolean = false,
        comboKeyboardBoundToOuter: Boolean = false,
    ): Boolean = resolveCompositorWindowFocusFlags(
        focusedWindowDisplayId = focusedWindowDisplayId,
        windowLocalImeActive = bridgeImeActive,
        localOverlayNeedsFocus = localOverlayNeedsFocus,
        localTextFieldFocused = localTextFieldFocused,
        hostSoftImeVisible = hostSoftImeVisible,
        hasEnabledKeyBindings = hasEnabledKeyBindings,
        isForegroundActivityWindow = isForegroundActivityWindow,
        comboKeyboardBoundToOuter = comboKeyboardBoundToOuter,
    ).notFocusable

    /**
     * Pure JVM-testable matcher for physical/Bluetooth keyboard IME language-switch keys and chords
     * (e.g. Ctrl+Space, Shift+Space, Meta+Space, Globe/Language-Switch, CJK toggle keys).
     */
    fun isImeSwitchShortcut(keyCode: Int, metaState: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_LANGUAGE_SWITCH,
            KeyEvent.KEYCODE_SWITCH_CHARSET,
            KeyEvent.KEYCODE_ZENKAKU_HANKAKU,
            KeyEvent.KEYCODE_EISU,
            KeyEvent.KEYCODE_KANA,
            KeyEvent.KEYCODE_HENKAN,
            KeyEvent.KEYCODE_MUHENKAN,
            KeyEvent.KEYCODE_KATAKANA_HIRAGANA -> return true
        }
        if (keyCode == KeyEvent.KEYCODE_SPACE) {
            val hasSwitchMod = (metaState and (KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON or KeyEvent.META_META_ON)) != 0
            val hasAlt = (metaState and KeyEvent.META_ALT_ON) != 0
            if (hasSwitchMod && !hasAlt) return true
        }
        return false
    }

    fun isForwardableKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_SLEEP,
        KeyEvent.KEYCODE_WAKEUP,
        KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_APP_SWITCH -> false
        else -> true
    }

    private val sideBackDeduplicator = io.github.lengsukq.opaldesk.protocol.CompositorGeometry.SideBackKeyDeduplicator()

    fun tryClaimMouseSideBack(uptimeMs: Long = android.os.SystemClock.uptimeMillis()): Boolean =
        sideBackDeduplicator.tryClaimSideButtonBack(uptimeMs)

    fun consumeDuplicateMouseBackKey(
        event: KeyEvent,
        uptimeMs: Long = android.os.SystemClock.uptimeMillis(),
    ): Boolean = sideBackDeduplicator.shouldSuppressDuplicateBackKey(event.keyCode, event.action, uptimeMs)

    fun recordBackKeyForwarded(uptimeMs: Long = android.os.SystemClock.uptimeMillis()) {
        sideBackDeduplicator.recordBackKeyForwarded(uptimeMs)
    }

    /**
     * Pure JVM-testable guard deciding whether a host KeyEvent may be forwarded to a background
     * VirtualDisplay window. While any local Compose text field (App Drawer / Spotlight / Widget
     * search / Notes) holds focus, BOTH ACTION_DOWN and ACTION_UP MUST stay on the host display:
     * Compose BasicTextField consumes ACTION_DOWN only, so letting ACTION_UP fall through would
     * inject into the background app and trigger daemon focusDisplay/focusTopTask theft (<1s).
     */
    fun shouldForwardKeyEventToFocusedWindow(
        action: Int,
        flags: Int,
        keyCode: Int,
        metaState: Int,
        forwardImeSwitch: Boolean,
        localComposeTextFieldFocused: Boolean,
    ): Boolean {
        if (localComposeTextFieldFocused) return false
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false
        if ((flags and KeyEvent.FLAG_CANCELED) != 0) return false
        if (!isForwardableKey(keyCode)) return false
        if (!forwardImeSwitch && isImeSwitchShortcut(keyCode, metaState)) return false
        return true
    }

    fun forwardToFocusedWindow(event: KeyEvent, forwardImeSwitch: Boolean = false): Boolean {
        val stamp = if (isPhysicalKeyboardEvent(event)) {
            io.github.lengsukq.opaldesk.input.WindowKeyEventStamp(
                keySequence(event), event.action, event.downTime, event.eventTime, event.repeatCount, event.metaState)
        } else null
        if (stamp != null && forwardedKeyEvents.alreadyForwarded(stamp)) return true
        if (event.action == KeyEvent.ACTION_UP || event.repeatCount > 0) {
            val consumed = forwardOwnedWindowKey(event)
            if (consumed && stamp != null) forwardedKeyEvents.record(stamp)
            return consumed
        }
        if (!shouldForwardKeyEventToFocusedWindow(
                action = event.action,
                flags = event.flags,
                keyCode = event.keyCode,
                metaState = event.metaState,
                forwardImeSwitch = forwardImeSwitch,
                localComposeTextFieldFocused = OpalImeFocusTracker.localComposeTextFieldFocused,
            )
        ) return false
        val focused = BridgeClient.sceneFlow.value.focusedWindow ?: return false
        if (!focused.isLive || focused.isMinimized) return false
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            sideBackDeduplicator.recordBackKeyForwarded(android.os.SystemClock.uptimeMillis())
        }
        val status = BridgeClient.statusFlow.value
        val remoteProtocol = io.github.lengsukq.opaldesk.compositor.isRemoteProtocolInput(
            io.github.lengsukq.opaldesk.compositor.remoteCastInputDesktop(), event.deviceId, event.device?.isVirtual == true)
        val native = !remoteProtocol && status.nativeKeyPassthrough && !status.restartRequired &&
            status.inputBackendMode != BridgeProtocol.InputBackend.UHID &&
            status.injectStatus != BridgeProtocol.InputBackend.STATUS_UHID
        val owner = OwnedWindowKey(focused, native,
            blocked = status.inputBackendMode == BridgeProtocol.InputBackend.SYSTEM &&
                isPhysicalKeyboardEvent(event) && !remoteProtocol && !native)
        windowKeyOwners.remember(keySequence(event), owner)
        injectOwnedWindowKey(owner, event)
        if (stamp != null) forwardedKeyEvents.record(stamp)
        return true
    }

    private fun forwardOwnedWindowKey(event: KeyEvent): Boolean {
        val sequence = keySequence(event)
        val owner = if (event.action == KeyEvent.ACTION_UP) windowKeyOwners.finish(sequence)
            else windowKeyOwners.owner(sequence)
        owner ?: return false
        val current = BridgeClient.sceneFlow.value.windows.firstOrNull {
            it.windowId == owner.window.windowId && it.displayId == owner.window.displayId &&
                it.taskId == owner.window.taskId && it.displayUniqueId == owner.window.displayUniqueId && it.isLive
        }
        // Never send the tail of an old sequence to a reused display or another task.
        if (current != null && BridgeClient.statusFlow.value.connected) {
            injectOwnedWindowKey(owner, event)
        }
        return true
    }

    private fun injectOwnedWindowKey(owner: OwnedWindowKey, event: KeyEvent) {
        if (owner.blocked) return
        val window = owner.window
        if (owner.native) {
            BridgeClient.injectNativeWindowKeyAsync(window, event)
            return
        }
        val effDeviceId = if (isPhysicalKeyboardEvent(event)) {
            event.deviceId
        } else {
            KeyCharacterMap.VIRTUAL_KEYBOARD
        }
        BridgeClient.injectGuardedWindowKeyAsync(
            window = window,
            action = event.action,
            keyCode = event.keyCode,
            metaState = event.metaState,
            deviceId = effDeviceId,
            scanCode = event.scanCode,
            repeatCount = event.repeatCount,
        )
    }

    fun commitTextToFocusedWindow(ctx: Context, text: String) {
        if (text.isEmpty()) return
        val appCtx = ctx.applicationContext
        val focused = BridgeClient.sceneFlow.value.focusedWindow?.takeIf { it.isLive } ?: return
        fun stillFocused(): Boolean = BridgeClient.sceneFlow.value.focusedWindow?.let {
            it.isLive && it.windowId == focused.windowId && it.displayId == focused.displayId &&
                it.taskId == focused.taskId && it.displayUniqueId == focused.displayUniqueId
        } == true && BridgeClient.statusFlow.value.connected
        // Serialize clipboard + Ctrl+V commits on a dedicated single thread so rapid consecutive
        // Chinese IME phrases in apps like WeChat never overwrite each other before pasting lands.
        textCommitExec.execute {
            if (!stillFocused()) return@execute
            // Fast path: when OpalDesk's built-in channel IME holds a live InputConnection to a
            // managed app window (never looping back into OpalDesk itself), commit directly with
            // zero clipboard mutation and zero Ctrl+V delay.
            val committedDirectly = io.github.lengsukq.opaldesk.ime.OpalDeskImeChannel.commitTextSync(
                text = text,
                rejectSelfPackage = true,
                selfPackageName = appCtx.packageName,
                expectedDisplayId = focused.displayId,
                expectedPackageName = focused.pkg,
            )
            if (committedDirectly) return@execute
            val clipLatch = CountDownLatch(1)
            val clipboardReady = java.util.concurrent.atomic.AtomicBoolean(false)
            mainHandler.post {
                try {
                    if (!stillFocused()) return@post
                    val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("OpalDesk", text))
                        clipboardReady.set(true)
                    }
                } catch (_: Throwable) {
                } finally {
                    clipLatch.countDown()
                }
            }
            try {
                if (!clipLatch.await(150L, TimeUnit.MILLISECONDS) || !clipboardReady.get()) return@execute
                Thread.sleep(32L)
                if (!stillFocused()) return@execute
                val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
                BridgeClient.injectGuardedWindowKeyAsync(focused, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, ctrl, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0)
                BridgeClient.injectGuardedWindowKeyAsync(focused, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_V, ctrl, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0)
                Thread.sleep(45L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}

/**
 * Imperative controller for summoning / hiding the host device's native system IME (Xiaomi / Sogou /
 * Gboard / Baidu / handwriting / voice) directly onto a SurfaceView cast stream or VirtualDisplay canvas.
 */
class NativeImeHostController {
    internal var bridgeView: NativeImeBridgeView? = null
    private val _pendingShowFlow = MutableStateFlow(false)
    val pendingShowFlow: StateFlow<Boolean> = _pendingShowFlow.asStateFlow()

    val isHardwareImeFocused: Boolean
        get() = bridgeView?.isHardwareImeFocused == true

    internal fun setPendingShow(pending: Boolean) {
        if (_pendingShowFlow.value != pending) {
            _pendingShowFlow.value = pending
        }
    }

    fun showKeyboard(inputType: Int = 0) {
        bridgeView?.showIme(inputType)
    }

    fun focusForHardwareIme(inputType: Int = 0) {
        setPendingShow(false)
        bridgeView?.focusForHardwareIme(inputType)
    }

    fun hideSoftKeyboardOnly() {
        setPendingShow(false)
        bridgeView?.hideSoftKeyboardOnly()
    }

    fun hideKeyboard() {
        setPendingShow(false)
        bridgeView?.hideIme()
    }

    fun toggleKeyboard(currentlyVisible: Boolean) {
        if (currentlyVisible) hideKeyboard() else showKeyboard()
    }
}

@Composable
fun rememberNativeImeHostController(): NativeImeHostController = remember { NativeImeHostController() }

/**
 * Invisible 1dp native [InputConnection] host that summons the device's built-in IME and routes
 * ASCII keys, Chinese/Unicode phrases, backspace, and Enter/Search actions seamlessly.
 */
@Composable
fun NativeImeBridgeHost(
    controller: NativeImeHostController,
    onSendKey: (action: Int, keyCode: Int, metaState: Int) -> Unit,
    onCommitText: (String) -> Unit,
    onComposingChanged: (String) -> Unit = {},
    onImeVisibilityChanged: (Boolean) -> Unit = {},
    hostWindow: android.view.Window? = null,
    notifyLocalBridgeFocus: Boolean = true,
    preferDirectCommitForAscii: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val curSendKey by rememberUpdatedState(onSendKey)
    val curCommitText by rememberUpdatedState(onCommitText)
    val curComposing by rememberUpdatedState(onComposingChanged)
    val curVisibility by rememberUpdatedState(onImeVisibilityChanged)
    val curHostWindow by rememberUpdatedState(hostWindow)

    DisposableEffect(controller) {
        onDispose {
            controller.hideKeyboard()
            controller.bridgeView = null
        }
    }

    AndroidView(
        modifier = modifier.size(1.dp),
        factory = { ctx ->
            NativeImeBridgeView(
                ctx = ctx,
                hostWindowProvider = { curHostWindow },
                onSendKey = { a, k, m -> curSendKey(a, k, m) },
                onCommitText = { txt -> curCommitText(txt) },
                onComposingChanged = { comp -> curComposing(comp) },
                onImeVisibilityChanged = { vis -> curVisibility(vis) },
                onPendingShowChanged = { pending -> controller.setPendingShow(pending) },
                notifyLocalBridgeFocus = notifyLocalBridgeFocus,
                preferDirectCommitForAscii = preferDirectCommitForAscii,
            ).also { v ->
                controller.bridgeView = v
            }
        },
        update = { v ->
            v.notifyLocalBridgeFocus = notifyLocalBridgeFocus
            v.preferDirectCommitForAscii = preferDirectCommitForAscii
            controller.bridgeView = v
        },
    )
}

@SuppressLint("ViewConstructor")
internal class NativeImeBridgeView(
    ctx: Context,
    private val hostWindowProvider: () -> android.view.Window?,
    private val onSendKey: (Int, Int, Int) -> Unit,
    private val onCommitText: (String) -> Unit,
    private val onComposingChanged: (String) -> Unit,
    private val onImeVisibilityChanged: (Boolean) -> Unit,
    private val onPendingShowChanged: (Boolean) -> Unit = {},
    @Volatile var notifyLocalBridgeFocus: Boolean = true,
    @Volatile var preferDirectCommitForAscii: Boolean = false,
) : View(ctx) {

    companion object {
        private const val DEFAULT_INPUT_TYPE =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE

        /**
         * Pure JVM-testable routing decision for committed IME segments:
         * - Remote cast viewers set [preferDirectCommitForAscii] = true so committed ASCII words/phrases
         *   flow as one atomic `TEXT_MODE_COMMIT_PASTE` frame instead of per-character `KEY_DOWN/UP` bursts.
         * - Local compositor hosts keep per-character key synthesis for short printable ASCII (<=64 chars)
         *   and use direct commit for Unicode / long segments.
         */
        internal fun shouldCommitSegmentDirectly(
            segment: String,
            preferDirectCommitForAscii: Boolean,
        ): Boolean {
            if (segment.isEmpty()) return false
            if (preferDirectCommitForAscii) return true
            return segment.length > 64 || !segment.all { it.code in 0x20..0x7E }
        }
    }

    private val keyCharMap: KeyCharacterMap? by lazy {
        try {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        } catch (_: Throwable) {
            null
        }
    }
    private var lastImeVisible = false
    private var pendingShowAfterFocus = false
    private var keepHardwareImeFocus = false
    private var claimedLocalImeFocus = false
    private var showAttemptGen = 0L
    private var lastRestartGeneration = -1L
    private var inputConnectionGeneration = 0L
    private var activeInputType = DEFAULT_INPUT_TYPE

    val isHardwareImeFocused: Boolean
        get() = keepHardwareImeFocus && hasFocus()

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (visible != lastImeVisible) {
                lastImeVisible = visible
                if (visible) {
                    pendingShowAfterFocus = false
                    onPendingShowChanged(false)
                }
                onImeVisibilityChanged(visible)
                if (!visible) {
                    onComposingChanged("")
                    if (!pendingShowAfterFocus && !keepHardwareImeFocus) {
                        onPendingShowChanged(false)
                        clearFocus()
                        if (claimedLocalImeFocus) {
                            claimedLocalImeFocus = false
                            if (notifyLocalBridgeFocus) {
                                BridgeClient.setLocalTextFieldFocusedOneway(false, resolveHostDisplayId())
                            }
                        }
                    }
                }
            }
            insets
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && pendingShowAfterFocus && isAttachedToWindow) {
            pendingShowAfterFocus = false
            triggerShowNow()
        }
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = activeInputType
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_SEND
        val generation = ++inputConnectionGeneration
        val composition = ImeCompositionBuffer()
        return object : BaseInputConnection(this, false) {
            private fun isCurrent() = generation == inputConnectionGeneration

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!isCurrent()) return false
                onComposingChanged("")
                val str = composition.commit(text)
                if (str.isNotEmpty()) {
                    dispatchCommittedString(str)
                }
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!isCurrent()) return false
                composition.update(text)
                onComposingChanged(composition.pending)
                return true
            }

            override fun finishComposingText(): Boolean {
                if (!isCurrent()) return false
                val pending = composition.finish()
                onComposingChanged("")
                if (pending.isNotEmpty()) dispatchCommittedString(pending)
                return true
            }

            override fun closeConnection() {
                composition.discard()
                if (isCurrent()) {
                    inputConnectionGeneration++
                    onComposingChanged("")
                }
                super.closeConnection()
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (!isCurrent()) return false
                repeat(beforeLength.coerceIn(0, 16)) {
                    sendTap(KeyEvent.KEYCODE_DEL)
                }
                repeat(afterLength.coerceIn(0, 16)) {
                    sendTap(KeyEvent.KEYCODE_FORWARD_DEL)
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (!isCurrent()) return false
                if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                    onSendKey(event.action, event.keyCode, event.metaState)
                    return true
                }
                return super.sendKeyEvent(event)
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                if (!isCurrent()) return false
                composition.discard()
                onComposingChanged("")
                sendTap(KeyEvent.KEYCODE_ENTER)
                return true
            }
        }
    }

    @Suppress("DEPRECATION")
    fun showIme(inputType: Int = 0) {
        activeInputType = if (inputType != 0) inputType else DEFAULT_INPUT_TYPE
        val gen = ++showAttemptGen
        pendingShowAfterFocus = true
        onPendingShowChanged(true)
        WorkstationKeyDispatcher.applyCompositorWindowFocusFlags(
            window = resolveOwnDisplayWindow(),
            flags = CompositorWindowFocusFlags(notFocusable = false, altFocusableIm = false),
        )
        requestFocus()
        if (notifyLocalBridgeFocus) {
            // Focus THIS view's hosting display in system_server (via synchronous Binder ack) BEFORE
            // calling showSoftInput() so Android 14-17 IMMS never rejects or misroutes the IME onto a
            // previously focused OpalWin-* VirtualDisplay or Display 0.
            val hostDispId = resolveHostDisplayId()
            claimedLocalImeFocus = true
            BridgeClient.setLocalTextFieldFocusedAndAwaitAck(true, hostDispId) {
                if (!isAttachedToWindow || showAttemptGen != gen) return@setLocalTextFieldFocusedAndAwaitAck
                if (!lastImeVisible) {
                    triggerShowNow()
                }
            }
        } else {
            claimedLocalImeFocus = false
            post {
                if (!isAttachedToWindow || showAttemptGen != gen) return@post
                if (!lastImeVisible) {
                    triggerShowNow()
                }
            }
        }
        postDelayed({
            if (!isAttachedToWindow || showAttemptGen != gen) return@postDelayed
            if (!lastImeVisible) {
                triggerShowNow()
            }
        }, 140L)
        postDelayed({
            if (!isAttachedToWindow || showAttemptGen != gen) return@postDelayed
            pendingShowAfterFocus = false
            onPendingShowChanged(false)
            if (!lastImeVisible) {
                // Soft IME stayed hidden (e.g. a physical keyboard suppresses soft input): release
                // focus and daemon localImeActive lock so window keyboard input never gets stranded.
                clearFocus()
                if (claimedLocalImeFocus) {
                    claimedLocalImeFocus = false
                    if (notifyLocalBridgeFocus && !OpalImeFocusTracker.localComposeTextFieldFocused) {
                        BridgeClient.setLocalTextFieldFocusedOneway(false, resolveHostDisplayId())
                    }
                }
            }
        }, 650L)
    }

    @Suppress("DEPRECATION")
    private fun triggerShowNow() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        // The acknowledgement, focus callback and delayed retry can all reach this method.
        // Restarting again while the keyboard is opening destroys the active composing buffer.
        if (hasFocus() && lastRestartGeneration != showAttemptGen) {
            lastRestartGeneration = showAttemptGen
            imm?.restartInput(this)
        }
        resolveOwnDisplayWindow()?.let { win ->
            WindowCompat.getInsetsController(win, this).show(WindowInsetsCompat.Type.ime())
        }
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun focusForHardwareIme(inputType: Int = 0) {
        showAttemptGen++
        pendingShowAfterFocus = false
        onPendingShowChanged(false)
        activeInputType = if (inputType != 0) inputType else DEFAULT_INPUT_TYPE
        keepHardwareImeFocus = true
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.restartInput(this)
        if (lastImeVisible) {
            hideSoftKeyboardOnly()
        }
    }

    fun hideSoftKeyboardOnly() {
        showAttemptGen++
        pendingShowAfterFocus = false
        onPendingShowChanged(false)
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        resolveOwnDisplayWindow()?.let { win ->
            WindowCompat.getInsetsController(win, this).hide(WindowInsetsCompat.Type.ime())
        }
    }

    fun hideIme() {
        showAttemptGen++
        pendingShowAfterFocus = false
        keepHardwareImeFocus = false
        onPendingShowChanged(false)
        onComposingChanged("")
        val shouldNotifyDaemon = claimedLocalImeFocus && notifyLocalBridgeFocus
        claimedLocalImeFocus = false
        if (shouldNotifyDaemon) {
            BridgeClient.setLocalTextFieldFocusedOneway(false, resolveHostDisplayId())
        }
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        resolveOwnDisplayWindow()?.let { win ->
            WindowCompat.getInsetsController(win, this).hide(WindowInsetsCompat.Type.ime())
        }
        clearFocus()
    }

    private fun resolveHostDisplayId(): Int {
        return display?.displayId
            ?: hostWindowProvider()?.decorView?.display?.displayId
            ?: android.view.Display.DEFAULT_DISPLAY
    }

    /**
     * Resolves the Window that actually owns this view's Display. Never falls back to a Display 0
     * Activity Window when this view is hosted inside a secondary-display Presentation.
     */
    private fun resolveOwnDisplayWindow(): android.view.Window? {
        hostWindowProvider()?.let { return it }
        val actWin = findHostActivity(context)?.window ?: return null
        val myDispId = display?.displayId ?: return actWin
        val actDispId = actWin.decorView.display?.displayId ?: android.view.Display.DEFAULT_DISPLAY
        return if (myDispId == actDispId) actWin else null
    }

    private fun dispatchCommittedString(raw: String) {
        val lines = raw.split('\n')
        lines.forEachIndexed { idx, segment ->
            if (segment.isNotEmpty()) {
                if (shouldCommitSegmentDirectly(segment, preferDirectCommitForAscii)) {
                    onCommitText(segment)
                } else {
                    val events = keyCharMap?.getEvents(segment.toCharArray())
                    if (events != null && events.isNotEmpty()) {
                        for (ev in events) {
                            onSendKey(ev.action, ev.keyCode, ev.metaState)
                        }
                    } else {
                        onCommitText(segment)
                    }
                }
            }
            if (idx < lines.lastIndex) {
                sendTap(KeyEvent.KEYCODE_ENTER)
            }
        }
    }

    private fun sendTap(keyCode: Int, metaState: Int = 0) {
        onSendKey(KeyEvent.ACTION_DOWN, keyCode, metaState)
        onSendKey(KeyEvent.ACTION_UP, keyCode, metaState)
    }

    private tailrec fun findHostActivity(ctx: Context?): Activity? = when (ctx) {
        is Activity -> ctx
        is ContextWrapper -> findHostActivity(ctx.baseContext)
        else -> null
    }
}
