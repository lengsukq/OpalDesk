package io.github.lengsukq.opalcast.prefs

import android.content.Context
import android.content.SharedPreferences
import io.github.lengsukq.opalcast.policy.ReceiverPolicy
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight SharedPreferences persistence for OpalCast receiver settings, per-host
 * permanent auth tokens, recent endpoints, and remote app usage sorting.
 */
object ReceiverPrefs {
    private const val PREF_NAME = "opalcast_receiver_prefs"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_LANGUAGE_PREF = "language_pref"
    private const val KEY_VIDEO_CODEC = "video_codec_pref"
    private const val KEY_PREFERRED_BITRATE_KBPS = "preferred_bitrate_kbps"
    private const val KEY_USB_TETHER_BETA = "usb_tether_beta"
    private const val KEY_CLIENT_ID = "receiver_client_id"
    private const val KEY_RECENT_PEERS = "recent_peers"
    private const val PREFIX_TOKEN = "auth_token_"
    private const val PREFIX_APP_COUNT = "app_launch_cnt_"
    private const val MAX_RECENT_PEERS = 6

    const val THEME_SYSTEM = 0
    const val THEME_LIGHT = 1
    const val THEME_DARK = 2

    val BITRATE_PRESETS_KBPS: IntArray = intArrayOf(0, 8_000, 16_000, 24_000, 36_000, 50_000, 80_000, 100_000)

    data class RecentPeer(
        val host: String,
        val port: Int,
        val label: String,
    )

    private fun prefs(ctx: Context): SharedPreferences =
        (ctx.applicationContext ?: ctx).getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getThemeMode(ctx: Context): Int =
        prefs(ctx).getInt(KEY_THEME_MODE, THEME_SYSTEM).coerceIn(THEME_SYSTEM, THEME_DARK)

    fun setThemeMode(ctx: Context, mode: Int) {
        prefs(ctx).edit().putInt(KEY_THEME_MODE, mode.coerceIn(THEME_SYSTEM, THEME_DARK)).apply()
    }

    fun getLanguagePref(ctx: Context): String =
        ReceiverLocalePolicy.normalizeLanguagePref(
            prefs(ctx).getString(KEY_LANGUAGE_PREF, ReceiverLocalePolicy.LANG_SYSTEM),
        )

    fun setLanguagePref(ctx: Context, pref: String) {
        prefs(ctx).edit().putString(KEY_LANGUAGE_PREF, ReceiverLocalePolicy.normalizeLanguagePref(pref)).apply()
    }

    fun getVideoCodecPref(ctx: Context): Int =
        ReceiverPolicy.normalizeCodecPreference(prefs(ctx).getInt(KEY_VIDEO_CODEC, ReceiverPolicy.CODEC_PREF_AUTO))

    fun setVideoCodecPref(ctx: Context, pref: Int) {
        prefs(ctx).edit().putInt(KEY_VIDEO_CODEC, ReceiverPolicy.normalizeCodecPreference(pref)).apply()
    }

    fun normalizeBitrateKbps(raw: Int): Int =
        if (raw <= 0) 0 else BITRATE_PRESETS_KBPS.firstOrNull { it == raw } ?: raw.coerceIn(2_500, 100_000)

    fun formatBitrateLabel(kbps: Int): String =
        if (kbps <= 0) "自动" else "${kbps / 1000} Mbps"

    fun getPreferredBitrateKbps(ctx: Context): Int =
        normalizeBitrateKbps(prefs(ctx).getInt(KEY_PREFERRED_BITRATE_KBPS, 0))

    fun setPreferredBitrateKbps(ctx: Context, kbps: Int) {
        prefs(ctx).edit().putInt(KEY_PREFERRED_BITRATE_KBPS, normalizeBitrateKbps(kbps)).apply()
    }

    fun isUsbTetherEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_USB_TETHER_BETA, false)

    fun setUsbTetherEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_USB_TETHER_BETA, enabled).apply()
    }

    @Synchronized
    fun getOrCreateClientId(ctx: Context): String {
        migrateTrust(ctx)
        val sp = prefs(ctx)
        val existing = sp.getString(KEY_CLIENT_ID, "").orEmpty()
        if (existing.isNotBlank()) return existing
        val created = "opalcast-" + UUID.randomUUID().toString().replace("-", "").take(16)
        sp.edit().putString(KEY_CLIENT_ID, created).apply()
        return created
    }

    /** Import only previously certificate-bound credentials; discard host-only tokens. */
    @Synchronized
    private fun migrateTrust(ctx: Context) {
        val sp = prefs(ctx)
        if (sp.getBoolean("certificate_trust_v2", false)) return
        val editor = sp.edit()
        val boundTokens = mutableMapOf<String, MutableSet<String>>()
        for (key in sp.all.keys) {
            if (key.startsWith("background_token:")) {
                val endpoint = key.removePrefix("background_token:")
                val fp = sp.getString("background_pin:" + endpoint, "").orEmpty()
                val token = sp.getString(key, "").orEmpty()
                if (fp.matches(Regex("[0-9a-f]{64}")) && token.isNotBlank())
                    boundTokens.getOrPut(fp) { mutableSetOf() }.add(token)
                editor.remove(key)
            } else if (key.startsWith(PREFIX_TOKEN)) editor.remove(key)
        }
        for ((fp, tokens) in boundTokens) if (tokens.size == 1) {
            io.github.lengsukq.opaldesk.net.Ipv6TlsPinStore.migrateBoundCredential(ctx, fp, tokens.single())
        }
        editor.putBoolean("certificate_trust_v2", true).apply()
    }

    /** Endpoint index is only a route hint; the token belongs to the certificate. */
    fun backgroundRouteFingerprint(ctx: Context, endpoint: String): String? {
        migrateTrust(ctx)
        val sp = prefs(ctx)
        val fingerprint = sp.getString("background_pin:" + endpoint, "").orEmpty()
        val token = io.github.lengsukq.opaldesk.net.Ipv6TlsPinStore.permanentToken(ctx, fingerprint)
        return if (fingerprint.matches(Regex("[0-9a-f]{64}")) && token.isNotBlank())
            fingerprint else null
    }

    fun rememberBackgroundRoute(ctx: Context, endpoint: String, fingerprint: String) {
        if (!fingerprint.matches(Regex("[0-9a-f]{64}"))) return
        prefs(ctx).edit().putString("background_pin:" + endpoint, fingerprint).apply()
    }

    fun clearBackgroundRoute(ctx: Context, endpoint: String) {
        prefs(ctx).edit().remove("background_pin:" + endpoint)
            .remove("background_token:" + endpoint).apply()
    }

    @Synchronized
    fun clearAllPeerAuthTokens(ctx: Context): Int {
        migrateTrust(ctx)
        val sp = prefs(ctx)
        val editor = sp.edit()
        var count = io.github.lengsukq.opaldesk.net.Ipv6TlsPinStore.permanentCredentialCount(ctx)
        for (k in sp.all.keys) {
            if (k.startsWith(PREFIX_TOKEN) || k.startsWith("background_token:")) {
                editor.remove(k)
                count++
            } else if (k.startsWith("background_pin:")) {
                editor.remove(k)
            }
        }
        editor.apply()
        io.github.lengsukq.opaldesk.net.Ipv6TlsPinStore.forgetAll(ctx)
        return count
    }

    fun getRecentPeers(ctx: Context): List<RecentPeer> {
        val raw = prefs(ctx).getString(KEY_RECENT_PEERS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<RecentPeer>()
        for (line in raw.lineSequence()) {
            val parts = line.split('|')
            if (parts.size < 2) continue
            val host = parts[0].trim()
            val port = parts[1].trim().toIntOrNull() ?: ReceiverPolicy.DEFAULT_CAST_PORT
            val label = parts.getOrNull(2)?.trim().orEmpty().ifBlank { host }
            if (host.isNotEmpty() && port in 1..65535) {
                out.add(RecentPeer(host, port, label))
            }
        }
        return out
    }

    fun recordRecentPeer(ctx: Context, host: String, port: Int, label: String) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.isRoute(cleanHost)) return
        val safeLabel = label.trim().replace("|", "").replace("\n", "").ifBlank { cleanHost }
        val existing = getRecentPeers(ctx).filterNot { it.host == cleanHost && it.port == port }
        val merged = (listOf(RecentPeer(cleanHost, port.coerceIn(1, 65535), safeLabel)) + existing).take(MAX_RECENT_PEERS)
        val serialized = merged.joinToString("\n") { "${it.host}|${it.port}|${it.label}" }
        prefs(ctx).edit().putString(KEY_RECENT_PEERS, serialized).apply()
    }

    private fun favoriteKey(host: String, port: Int, appKey: String): String =
        "workspace_favorite_${host.length}:$host:$port:$appKey"

    fun isWorkspaceFavorite(ctx: Context, host: String, port: Int, appKey: String): Boolean =
        prefs(ctx).getBoolean(favoriteKey(host, port, appKey), false)

    fun toggleWorkspaceFavorite(ctx: Context, host: String, port: Int, appKey: String) {
        if (io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.isRoute(host)) return
        val key = favoriteKey(host, port, appKey)
        val sp = prefs(ctx)
        if (sp.getBoolean(key, false)) sp.edit().remove(key).apply()
        else sp.edit().putBoolean(key, true).apply()
    }

    private fun workspaceUsageKey(host: String, port: Int, appKey: String): String =
        "workspace_usage_${host.trim().length}:${host.trim()}:$port:$appKey"

    data class WorkspaceApp(val appKey: String, val label: String, val lastUsed: Long)
    private fun workspaceAppsKey(host: String, port: Int): String =
        "workspace_apps_${host.trim().length}:${host.trim()}:$port"

    fun getWorkspaceApps(ctx: Context, host: String, port: Int): List<WorkspaceApp> {
        val raw = prefs(ctx).getString(workspaceAppsKey(host, port), "[]") ?: "[]"
        val array = runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val key = item.optString("key")
            if (key.isBlank()) null else WorkspaceApp(key, item.optString("label", key), item.optLong("lastUsed"))
        }.sortedWith(compareByDescending<WorkspaceApp> {
            isWorkspaceFavorite(ctx, host, port, it.appKey)
        }.thenByDescending { it.lastUsed })
    }

    fun rememberWorkspaceApp(ctx: Context, host: String, port: Int, appKey: String, label: String, launched: Boolean) {
        if (io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.isRoute(host)) return
        val previous = getWorkspaceApps(ctx, host, port)
        val old = previous.firstOrNull { it.appKey == appKey }
        val current = WorkspaceApp(appKey, label, if (launched) System.currentTimeMillis() else old?.lastUsed ?: 0L)
        val merged = (listOf(current) + previous.filterNot { it.appKey == appKey })
            .filter { it.lastUsed > 0L || isWorkspaceFavorite(ctx, host, port, it.appKey) }
        val favorites = merged.filter { isWorkspaceFavorite(ctx, host, port, it.appKey) }
        val recents = merged.filterNot { isWorkspaceFavorite(ctx, host, port, it.appKey) }.sortedByDescending { it.lastUsed }.take(24)
        val array = JSONArray()
        (favorites + recents).forEach { app ->
            array.put(JSONObject().put("key", app.appKey).put("label", app.label).put("lastUsed", app.lastUsed))
        }
        prefs(ctx).edit().putString(workspaceAppsKey(host, port), array.toString()).apply()
    }

    fun getWorkspaceLayout(ctx: Context): Int = prefs(ctx).getInt("workspace_layout", 1).coerceIn(0, 2)
    fun setWorkspaceLayout(ctx: Context, mode: Int) {
        prefs(ctx).edit().putInt("workspace_layout", mode.coerceIn(0, 2)).apply()
    }

    fun recordWorkspaceAppLaunch(ctx: Context, host: String, port: Int, appKey: String) {
        if (io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.isRoute(host)) return
        val sp = prefs(ctx)
        val key = workspaceUsageKey(host, port, appKey)
        sp.edit().putInt(key, (sp.getInt(key, 0).coerceIn(0, 999999) + 1)).apply()
    }

    fun getWorkspaceAppLaunchCount(ctx: Context, host: String, port: Int, appKey: String): Int =
        prefs(ctx).getInt(workspaceUsageKey(host, port, appKey), 0)

    fun recordAppLaunch(ctx: Context, pkg: String) {
        val clean = pkg.trim()
        if (clean.isEmpty()) return
        val sp = prefs(ctx)
        val next = sp.getInt(PREFIX_APP_COUNT + clean, 0) + 1
        sp.edit().putInt(PREFIX_APP_COUNT + clean, next).apply()
    }

    fun getAppLaunchCount(ctx: Context, pkg: String): Int =
        prefs(ctx).getInt(PREFIX_APP_COUNT + pkg.trim(), 0)
}
