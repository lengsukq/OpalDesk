package io.github.lengsukq.opaldesk.ime

import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher

/**
 * Ultra-lightweight (~5 KB, zero UI, zero embedded dictionary) silent text-commit & event pipe
 * used exclusively during remote `OpalCast` sessions.
 *
 * Automatically yields Display 0 back to the user's backed-up phone IME whenever the user taps an
 * editable field on Phone Display 0 while casting.
 */
class OpalDeskImeService : InputMethodService() {
    companion object {
        private const val TAG = "OpalBridgeIME"
        private const val YIELD_COOLDOWN_MS = 1_500L
    }

    private var lastYieldUptimeMs: Long = 0L

    private val connectionAdapter = object : ImeConnectionAdapter {
        override fun beginBatchEdit(): Boolean =
            runCatching { currentInputConnection?.beginBatchEdit() == true }.getOrDefault(false)

        override fun endBatchEdit(): Boolean =
            runCatching { currentInputConnection?.endBatchEdit() == true }.getOrDefault(false)

        override fun commitText(text: String, newCursorPosition: Int): Boolean =
            runCatching { currentInputConnection?.commitText(text, newCursorPosition) == true }.getOrDefault(false)

        override fun sendEnterKey(): Boolean =
            runCatching {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                true
            }.getOrDefault(false)
    }

    override fun onCreate() {
        super.onCreate()
        OpalLogStore.init(applicationContext)
        BridgeClient.bindAppContext(applicationContext)
        OpalDeskImeChannel.attachService(connectionAdapter)
        OpalLogStore.i(TAG, "OpalDeskImeService (lightweight cast pipe) attached")
    }

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return false
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View = View(this).apply {
        visibility = View.GONE
        layoutParams = ViewGroup.LayoutParams(0, 0)
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        val pkg = attribute?.packageName.orEmpty()
        val inputType = attribute?.inputType ?: 0
        val imeOptions = attribute?.imeOptions ?: 0
        val fieldId = attribute?.fieldId ?: 0
        val imeDispId = resolveCurrentImeDisplayId()
        val accepting = OpalDeskImeChannelCore.isAcceptingTextInput(inputType, imeOptions)

        if (shouldYieldToPhoneIme(imeDispId, pkg, accepting)) {
            yieldToDisplay0OriginalIme(pkg, inputType)
            return
        }

        OpalDeskImeChannel.onStartInput(
            packageName = pkg,
            inputType = inputType,
            imeOptions = imeOptions,
            fieldId = fieldId,
            imeDisplayId = imeDispId,
            expectedAdapter = connectionAdapter,
        )
    }

    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        val attr = currentInputEditorInfo
        val pkg = attr?.packageName.orEmpty()
        val inputType = attr?.inputType ?: 0
        val imeOptions = attr?.imeOptions ?: 0
        val fieldId = attr?.fieldId ?: 0
        val imeDispId = resolveCurrentImeDisplayId()
        val accepting = OpalDeskImeChannelCore.isAcceptingTextInput(inputType, imeOptions)
        if (!accepting) return false

        if (shouldYieldToPhoneIme(imeDispId, pkg, accepting = true)) {
            yieldToDisplay0OriginalIme(pkg, inputType)
            return false
        }

        val curEd = OpalDeskImeChannel.editorStateFlow.value
        if (!curEd.inputActive || curEd.packageName != pkg || curEd.fieldId != fieldId) {
            OpalDeskImeChannel.onStartInput(
                packageName = pkg,
                inputType = inputType,
                imeOptions = imeOptions,
                fieldId = fieldId,
                imeDisplayId = imeDispId,
                expectedAdapter = connectionAdapter,
            )
        }
        BridgeClient.notifyBridgeImeEventAsync(
            eventType = BridgeProtocol.BridgeImeEvent.SHOW_REQUESTED,
            imeDisplayId = imeDispId,
            inputType = inputType,
            pkg = pkg,
        )
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (BridgeClient.tryWakeHostScreenFromKeyEvent(event)) return true
        if (WorkstationKeyDispatcher.consumeDuplicateMouseBackKey(event)) return true
        if (WorkstationKeyDispatcher.handleGlobalShortcut(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (WorkstationKeyDispatcher.consumeDuplicateMouseBackKey(event)) return true
        if (WorkstationKeyDispatcher.handleGlobalShortcut(event)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onWindowHidden() {
        val cur = OpalDeskImeChannel.editorStateFlow.value
        val imeDispId = resolveCurrentImeDisplayId()
        val pkg = cur.packageName.ifEmpty { currentInputEditorInfo?.packageName.orEmpty() }
        if (imeDispId > 0 || cur.inputActive) {
            BridgeClient.notifyBridgeImeEventAsync(
                eventType = BridgeProtocol.BridgeImeEvent.HIDE_OR_FINISH,
                imeDisplayId = imeDispId,
                pkg = pkg,
            )
        }
        super.onWindowHidden()
    }

    override fun onFinishInput() {
        val prev = OpalDeskImeChannel.editorStateFlow.value
        OpalDeskImeChannel.onFinishInput(connectionAdapter)
        if (prev.imeDisplayId > 0 || prev.inputActive) {
            BridgeClient.notifyBridgeImeEventAsync(
                eventType = BridgeProtocol.BridgeImeEvent.HIDE_OR_FINISH,
                imeDisplayId = prev.imeDisplayId.coerceAtLeast(Display.DEFAULT_DISPLAY),
                pkg = prev.packageName,
            )
        }
        super.onFinishInput()
    }

    override fun onDestroy() {
        OpalDeskImeChannel.detachService(connectionAdapter)
        super.onDestroy()
    }

    private fun resolveCurrentImeDisplayId(): Int {
        val winDisp = runCatching { window?.window?.decorView?.display?.displayId }.getOrNull()
        if (winDisp != null && winDisp >= 0) return winDisp
        val ctxDisp = runCatching { display?.displayId }.getOrNull()
        if (ctxDisp != null && ctxDisp >= 0) return ctxDisp
        return Display.DEFAULT_DISPLAY
    }

    private fun shouldYieldToPhoneIme(imeDispId: Int, targetPkg: String, accepting: Boolean): Boolean {
        val scene = BridgeClient.sceneFlow.value
        val focusedLivePkg = scene.focusedWindow?.takeIf { it.isLive && !it.isMinimized }?.pkg
        val liveWindowPkgs = scene.windows
            .asSequence()
            .filter { it.isLive && !it.isMinimized && it.pkg.isNotEmpty() }
            .map { it.pkg }
            .toSet()
        val standalonePkgs = BridgeClient.remoteStatusFlow.value.activeStandalonePackages
        val openLiveWindowPkgs = if (standalonePkgs.isEmpty()) liveWindowPkgs else (liveWindowPkgs + standalonePkgs)
        val hostScreenOff = BridgeClient.statusFlow.value.hostScreenOff
        return OpalDeskImeChannelCore.shouldYieldToDisplay0OriginalIme(
            imeDisplayId = imeDispId,
            localDesktopPinned = BridgeClient.isLocalDesktopPinned(),
            acceptingText = accepting,
            focusedLiveWindowPkg = focusedLivePkg,
            targetPkg = targetPkg,
            hostScreenOff = hostScreenOff,
            openLiveWindowPkgs = openLiveWindowPkgs,
        )
    }

    private fun yieldToDisplay0OriginalIme(pkg: String, inputType: Int) {
        val now = SystemClock.uptimeMillis()
        if (lastYieldUptimeMs > 0L && (now - lastYieldUptimeMs) < YIELD_COOLDOWN_MS) return
        lastYieldUptimeMs = now

        val cachedOrig = BridgeClient.imeStateFlow.value.originalImeId.trim()
        if (cachedOrig.isNotEmpty() && !BridgeProtocol.isManagedOpalImeId(cachedOrig)) {
            runCatching { switchInputMethod(cachedOrig) }
        }
        BridgeClient.notifyBridgeImeEventAsync(
            eventType = BridgeProtocol.BridgeImeEvent.YIELD_TO_DISPLAY0,
            imeDisplayId = Display.DEFAULT_DISPLAY,
            inputType = inputType,
            pkg = pkg,
        ) { daemonOrig ->
            val resolved = daemonOrig.trim()
            if (resolved.isNotEmpty() &&
                !BridgeProtocol.isManagedOpalImeId(resolved) &&
                resolved != cachedOrig
            ) {
                runCatching { switchInputMethod(resolved) }
            }
        }
    }
}
