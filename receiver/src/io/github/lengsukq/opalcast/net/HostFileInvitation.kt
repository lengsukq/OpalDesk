package io.github.lengsukq.opalcast.net

import org.json.JSONObject
import java.util.UUID

internal data class HostFileInvitation(val id: String, val name: String, val size: Long, val expiresAt: Long, val url: String? = null, val accepted: Boolean = false) {
    val path: String get() = "/__opal_offer__/$id"
    fun isLive(now: Long) = now < expiresAt
    companion object {
        fun decode(event: JSONObject, now: Long): HostFileInvitation? {
            val action = event.optString("action")
            if (action !in listOf("file_offer", "link_offer")) return null
            val id = event.optString("id")
            if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
            val name = event.optString("name")
            if (SharedContentPolicy.destination(name) == null) return null
            val size = event.optLong("size", -1)
            if (size !in 0..(512L * 1024 * 1024)) return null
            val ttl = event.optLong("ttlMs", -1)
            if (ttl !in 1..600_000L) return null
            val url = if (action == "link_offer") SharedContentPolicy.webLink(event.optString("url")) ?: return null else null
            if (url != null && size != 0L) return null
            return HostFileInvitation(id, name, size, now + ttl, url)
        }
    }
}
