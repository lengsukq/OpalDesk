package io.github.lengsukq.opaldesk.ui

/** Uncommitted text belongs to one InputConnection, not the remote document. */
internal class ImeCompositionBuffer {
    var pending: String = ""
        private set

    fun update(text: CharSequence?) {
        pending = text?.toString().orEmpty()
    }

    fun commit(text: CharSequence?): String {
        pending = ""
        return text?.toString().orEmpty()
    }

    fun finish(): String = pending.also { pending = "" }

    fun discard() { pending = "" }
}
