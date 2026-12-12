package io.github.lengsukq.opalcast.net

import org.json.JSONObject

/** Small immutable metadata only: album art is not retained in the device pool. */
internal data class RemoteMediaState(val active: Boolean, val title: String, val artist: String,
                                     val appLabel: String, val playing: Boolean) {
    companion object {
        fun validAction(op: String): Boolean = op in setOf("play", "pause", "toggle", "next", "previous")
        fun decode(payload: ByteArray): RemoteMediaState? = runCatching {
            val json = JSONObject(String(payload, Charsets.UTF_8))
            RemoteMediaState(json.optBoolean("active"), json.optString("title").take(512),
                json.optString("artist").take(512), json.optString("appLabel").take(256),
                json.optBoolean("playing"))
        }.getOrNull()
    }
}
