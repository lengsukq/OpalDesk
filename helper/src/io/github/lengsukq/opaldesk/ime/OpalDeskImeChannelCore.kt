package io.github.lengsukq.opaldesk.ime

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol

enum class InputModality {
    UNKNOWN,
    TOUCH,
    MOUSE,
    KEYBOARD,
}

/** Immutable snapshot of the editor currently attached to [OpalDeskImeService]. */
data class ImeEditorSnapshot(
    val serviceBound: Boolean = false,
    val inputActive: Boolean = false,
    val packageName: String = "",
    val inputType: Int = 0,
    val imeOptions: Int = 0,
    val fieldId: Int = 0,
    val acceptingText: Boolean = false,
    val imeDisplayId: Int = -1,
)

/** Pure JVM-testable adapter abstracting Android's `InputConnection`. */
interface ImeConnectionAdapter {
    fun beginBatchEdit(): Boolean
    fun endBatchEdit(): Boolean
    fun commitText(text: String, newCursorPosition: Int): Boolean
    fun sendEnterKey(): Boolean
}

/**
 * Pure JVM-testable state machine, policy evaluator, and text-commit engine behind
 * [OpalDeskImeChannel] and the lightweight in-process [OpalDeskImeService] remote-cast pipe.
 */
class OpalDeskImeChannelCore {
    companion object {
        const val MAX_COMMIT_CHARS = 65_536
        const val TYPE_TEXT_FLAG_MULTI_LINE = 0x00020000
        const val TOUCH_TAP_FRESH_WINDOW_MS = 5_000L

        fun isAcceptingTextInput(inputType: Int, imeOptions: Int): Boolean =
            inputType != 0 || imeOptions != 0

        fun normalizeNewlines(raw: String): String {
            if (!raw.contains('\r')) return raw
            return raw.replace("\r\n", "\n").replace('\r', '\n')
        }

        /**
         * Decides whether [OpalDeskImeService] should yield back to the user's original phone IME
         * (`switchInputMethod(originalImeId)`) because the user tapped an editable text box on
         * Phone Display 0 while remote casting or external desktop is active in the background.
         */
        fun shouldYieldToDisplay0OriginalIme(
            imeDisplayId: Int,
            localDesktopPinned: Boolean,
            acceptingText: Boolean,
            focusedLiveWindowPkg: String?,
            targetPkg: String,
            hostScreenOff: Boolean = false,
            openLiveWindowPkgs: Set<String> = emptySet(),
        ): Boolean {
            if (!acceptingText) return false
            if (localDesktopPinned) return false
            if (hostScreenOff) return false
            if (imeDisplayId > 0) return false
            if (!focusedLiveWindowPkg.isNullOrEmpty() && focusedLiveWindowPkg == targetPkg) {
                return false
            }
            if (targetPkg.isNotEmpty() && openLiveWindowPkgs.contains(targetPkg)) {
                return false
            }
            return true
        }

        /**
         * Soft-keyboard popup policy shared by remote cast receivers:
         * - No physical keyboard -> always show.
         * - Explicit user SHOW -> always show; explicit HIDE -> never auto-show.
         * - Physical/Bluetooth keyboard connected in AUTO/SYSTEM mode -> show only after a fresh
         *   touchscreen tap ([InputModality.TOUCH]).
         */
        fun shouldAutoShowSoftKeyboardForModality(
            physicalKeyboardDetected: Boolean,
            showImeWithHardKeyboardMode: Int,
            lastModality: InputModality,
            msSinceLastPointerDown: Long,
        ): Boolean {
            if (!physicalKeyboardDetected) return true
            if (showImeWithHardKeyboardMode == BridgeProtocol.HardKbdSoftIme.SHOW) return true
            if (showImeWithHardKeyboardMode == BridgeProtocol.HardKbdSoftIme.HIDE) return false
            return lastModality == InputModality.TOUCH &&
                msSinceLastPointerDown in 0L..TOUCH_TAP_FRESH_WINDOW_MS
        }
    }

    private val lock = Any()
    private var adapter: ImeConnectionAdapter? = null
    private var snapshot = ImeEditorSnapshot()

    fun currentEditorSnapshot(): ImeEditorSnapshot = synchronized(lock) { snapshot }

    fun onServiceAttached(connectionAdapter: ImeConnectionAdapter) {
        synchronized(lock) {
            adapter = connectionAdapter
            snapshot = snapshot.copy(serviceBound = true)
        }
    }

    fun onServiceDetached(connectionAdapter: ImeConnectionAdapter) {
        synchronized(lock) {
            if (adapter === connectionAdapter) {
                adapter = null
                snapshot = ImeEditorSnapshot()
            }
        }
    }

    fun onStartInput(
        packageName: String,
        inputType: Int,
        imeOptions: Int,
        fieldId: Int,
        imeDisplayId: Int = -1,
        expectedAdapter: ImeConnectionAdapter? = null,
    ) {
        val cleanPkg = packageName.trim()
        val accepting = isAcceptingTextInput(inputType, imeOptions)
        synchronized(lock) {
            if (expectedAdapter != null && adapter !== null && adapter !== expectedAdapter) {
                return
            }
            snapshot = ImeEditorSnapshot(
                serviceBound = adapter != null,
                inputActive = true,
                packageName = cleanPkg,
                inputType = inputType,
                imeOptions = imeOptions,
                fieldId = fieldId,
                acceptingText = accepting,
                imeDisplayId = imeDisplayId,
            )
        }
    }

    fun onFinishInput(expectedAdapter: ImeConnectionAdapter? = null) {
        synchronized(lock) {
            if (expectedAdapter != null && adapter !== null && adapter !== expectedAdapter) {
                return
            }
            snapshot = snapshot.copy(
                inputActive = false,
                packageName = "",
                inputType = 0,
                imeOptions = 0,
                fieldId = 0,
                acceptingText = false,
                imeDisplayId = -1,
            )
        }
    }

    fun canCommitNow(
        text: String,
        rejectSelfPackage: Boolean,
        selfPackageName: String,
        expectedDisplayId: Int = -1,
        expectedPackageName: String = "",
    ): Boolean {
        if (text.isEmpty() || text.length > MAX_COMMIT_CHARS) return false
        val st = synchronized(lock) {
            if (adapter == null) return false
            snapshot
        }
        if (!st.serviceBound || !st.inputActive || !st.acceptingText) return false
        if (rejectSelfPackage && selfPackageName.isNotEmpty() && st.packageName == selfPackageName) {
            return false
        }
        if (expectedDisplayId > 0 && st.imeDisplayId > 0 && st.imeDisplayId != expectedDisplayId) {
            return false
        }
        if (expectedDisplayId == 0 && st.imeDisplayId > 0) {
            return false
        }
        val cleanExpectedPkg = expectedPackageName.trim()
        if (cleanExpectedPkg.isNotEmpty() && st.packageName.isNotEmpty() && st.packageName != cleanExpectedPkg) {
            return false
        }
        return true
    }

    fun commitTextDirect(
        text: String,
        rejectSelfPackage: Boolean = false,
        selfPackageName: String = "",
        expectedDisplayId: Int = -1,
        expectedPackageName: String = "",
    ): Boolean {
        if (!canCommitNow(text, rejectSelfPackage, selfPackageName, expectedDisplayId, expectedPackageName)) {
            return false
        }
        val (conn, st) = synchronized(lock) { adapter to snapshot }
        if (conn == null || !st.inputActive || !st.acceptingText) return false

        val normalized = normalizeNewlines(text)
        if (!normalized.contains('\n')) {
            return conn.commitText(normalized, 1)
        }

        val multiLine = (st.inputType and TYPE_TEXT_FLAG_MULTI_LINE) != 0
        val lines = normalized.split('\n')
        conn.beginBatchEdit()
        return try {
            var allOk = true
            lines.forEachIndexed { idx, segment ->
                if (segment.isNotEmpty()) {
                    if (!conn.commitText(segment, 1)) allOk = false
                }
                if (idx < lines.lastIndex) {
                    val newlineOk = if (multiLine) conn.commitText("\n", 1) else conn.sendEnterKey()
                    if (!newlineOk) allOk = false
                }
            }
            allOk
        } finally {
            conn.endBatchEdit()
        }
    }
}
