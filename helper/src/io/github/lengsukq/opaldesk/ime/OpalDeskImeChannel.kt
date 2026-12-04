package io.github.lengsukq.opaldesk.ime

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-process singleton channel coordinating the lightweight [OpalDeskImeService] remote-cast text
 * pipe (used exclusively during `OpalCast` sessions so remote receivers commit UTF-8 text cleanly
 * without clobbering the host clipboard).
 */
object OpalDeskImeChannel {
    private const val MAIN_THREAD_COMMIT_TIMEOUT_MS = 350L

    private val core = OpalDeskImeChannelCore()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val _editorStateFlow = MutableStateFlow(ImeEditorSnapshot())
    val editorStateFlow: StateFlow<ImeEditorSnapshot> = _editorStateFlow.asStateFlow()

    fun attachService(adapter: ImeConnectionAdapter) {
        core.onServiceAttached(adapter)
        _editorStateFlow.value = core.currentEditorSnapshot()
    }

    fun detachService(adapter: ImeConnectionAdapter) {
        core.onServiceDetached(adapter)
        _editorStateFlow.value = core.currentEditorSnapshot()
    }

    fun onStartInput(
        packageName: String,
        inputType: Int,
        imeOptions: Int,
        fieldId: Int,
        imeDisplayId: Int = -1,
        expectedAdapter: ImeConnectionAdapter? = null,
    ) {
        core.onStartInput(packageName, inputType, imeOptions, fieldId, imeDisplayId, expectedAdapter)
        _editorStateFlow.value = core.currentEditorSnapshot()
    }

    fun onFinishInput(expectedAdapter: ImeConnectionAdapter? = null) {
        core.onFinishInput(expectedAdapter)
        _editorStateFlow.value = core.currentEditorSnapshot()
    }

    fun commitTextSync(
        text: String,
        rejectSelfPackage: Boolean = false,
        selfPackageName: String = "",
        expectedDisplayId: Int = -1,
        expectedPackageName: String = "",
    ): Boolean {
        if (text.isEmpty() || text.length > OpalDeskImeChannelCore.MAX_COMMIT_CHARS) return false
        if (!core.canCommitNow(text, rejectSelfPackage, selfPackageName, expectedDisplayId, expectedPackageName)) {
            return false
        }
        return runOnMainSync {
            core.commitTextDirect(text, rejectSelfPackage, selfPackageName, expectedDisplayId, expectedPackageName)
        }
    }

    private fun runOnMainSync(action: () -> Boolean): Boolean {
        val mainLooper = Looper.getMainLooper() ?: return action()
        if (Looper.myLooper() == mainLooper) {
            return runCatching(action).getOrDefault(false)
        }
        val result = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val posted = mainHandler.post {
            try {
                result.set(runCatching(action).getOrDefault(false))
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return false
        return try {
            if (latch.await(MAIN_THREAD_COMMIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                result.get()
            } else {
                false
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
