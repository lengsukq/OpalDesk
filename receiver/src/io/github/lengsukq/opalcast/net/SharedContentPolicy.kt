package io.github.lengsukq.opalcast.net

/** Incoming share metadata is untrusted; it must never change the remote directory. */
internal object SharedContentPolicy {
    const val MAX_ITEMS = 16
    fun destination(name: String?): String? {
        val value = name?.takeIf { it.isNotBlank() && !it.startsWith('.') } ?: return null
        if (value.any { it == '/' || it == '\\' || it.isISOControl() } ||
            value.toByteArray(Charsets.UTF_8).size > 255) return null
        return "/sdcard/Download/$value"
    }
    fun validText(text: String): Boolean = text.isNotEmpty() &&
        text.toByteArray(Charsets.UTF_8).size <= 256 * 1024
    fun webLink(raw: String): String? = runCatching {
        require(raw.length in 1..2048 && raw.none { it.isWhitespace() || it.isISOControl() || it == '\\' })
        val uri = java.net.URI(raw)
        require(uri.scheme.equals("http", true) || uri.scheme.equals("https", true))
        require(uri.host != null && uri.rawUserInfo == null && uri.port <= 65535)
        uri.toASCIIString().takeIf { it.length <= 2048 }
    }.getOrNull()
}
