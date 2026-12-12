package io.github.lengsukq.opalcast.net

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.lengsukq.opalcast.prefs.ReceiverPrefs
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject

/** Process-scoped lightweight control sessions; no Activity, Surface, audio or Wi-Fi
 * performance lock is retained. All ownership changes happen on the main looper. */
internal object BackgroundDevicePool {
    // Saved Activity state must not revive a route ID after process death.
    val processEpoch = java.util.UUID.randomUUID().toString()
    enum class State { OFFLINE, CONNECTING, ONLINE, FAILED }
    data class Snapshot(val key: String, val name: String, val state: State)
    data class FileTarget(val host: String, val port: Int, val name: String, val fingerprint: String)
    data class ShareTarget(val file: FileTarget, val route: Long)
    data class Notification(val route: Long, val device: String, val item: JSONObject)
    data class ClipboardSource(val route: Long, val device: String, val text: String?, val png: ByteArray?, val revision: Long)
    data class MediaSource(val route: Long, val device: String, val media: RemoteMediaState)
    data class IncomingShare(val route: Long, val device: String, val fingerprint: String, val invitation: HostFileInvitation)
    private class Entry(
        val host: String, val port: Int, var name: String,
        val retryCycle: BackgroundRouteRetry = BackgroundRouteRetry(),
    ) {
        val key = CastTargetGate.endpoint(host, port)
        var state = State.OFFLINE
        var client: OpalCastClient? = null
        var generation = 0L
        var retry: Runnable? = null
        var fingerprint = ""
        var trusted = false
        var route = 0L
        val notifications = linkedMapOf<String, JSONObject>()
        var clipboardText: String? = null
        var clipboardImage: ByteArray? = null
        var clipboardRevision = 0L
        var media: RemoteMediaState? = null
        var deviceStatus: RemoteDeviceStatus? = null
        val incomingShares = linkedMapOf<String, HostFileInvitation>()
    }

    fun fileTarget(fingerprint: String): FileTarget? = entries.values.firstOrNull {
        it.state == State.ONLINE && it.fingerprint.equals(fingerprint, ignoreCase = true) &&
            it.client?.remoteFiles?.isOnline() == true
    }?.let { FileTarget(it.host, it.port, it.name, it.fingerprint) }
    // All entry points must contend for the same per-device bulk lease.
    val bulkTransferGate = BulkTransferGate()
    fun shareTargets(): List<ShareTarget> = entries.values.filter {
        it.state == State.ONLINE && it.fingerprint.matches(Regex("[0-9a-f]{64}")) &&
            it.client?.remoteFiles?.isOnline() == true
    }.map { ShareTarget(FileTarget(it.host, it.port, it.name, it.fingerprint), it.route) }
    fun incomingShares(): List<IncomingShare> {
        val now = android.os.SystemClock.elapsedRealtime()
        return entries.values.filter { it.state == State.ONLINE }.flatMap { entry ->
            entry.incomingShares.values.filter { it.isLive(now) }.map { IncomingShare(entry.route, entry.name, entry.fingerprint, it) }
        }
    }
    fun incomingShare(route: Long, id: String): IncomingShare? = incomingShares().firstOrNull {
        it.route == route && it.invitation.id == id
    }
    fun incomingShareSession(route: Long, id: String): RemoteFileSession? {
        val share = incomingShare(route, id) ?: return null
        if (share.invitation.url != null) return null
        val entry = entries.values.firstOrNull { it.route == route && it.state == State.ONLINE } ?: return null
        val channel = entry.client?.remoteFiles?.takeIf { it.isOnline() } ?: return null
        if (!share.invitation.accepted) {
            val accepted = share.invitation.copy(expiresAt = android.os.SystemClock.elapsedRealtime() + 30 * 60_000L, accepted = true)
            entry.incomingShares[id] = accepted
            handler.postDelayed({
                if (entry.route == route && entry.incomingShares[id] === accepted) {
                    entry.incomingShares.remove(id); appContext?.let { IncomingShareNotifications.cancel(it, route, id) }; publish()
                }
            }, 30 * 60_000L)
        }
        return channel
    }
    fun finishIncomingShare(route: Long, id: String, accepted: Boolean): Boolean {
        val entry = entries.values.firstOrNull { it.route == route && it.state == State.ONLINE } ?: return false
        if (entry.incomingShares.remove(id) == null) return false
        appContext?.let { IncomingShareNotifications.cancel(it, route, id) }
        val sent = entry.client?.sendNotificationAction(JSONObject().put("op", if (accepted) "share_done" else "share_reject").put("key", id)) == true
        publish()
        return sent
    }
    private val handler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private val entries = linkedMapOf<String, Entry>()
    private data class VerifiedRoute(val host: String, val port: Int, val fingerprint: String)
    // An address is only an alias after certificate-authenticated approval.
    // Keep one live management socket per physical device, not per address.
    private val verifiedRoutes = linkedMapOf<String, VerifiedRoute>()
    private fun entryFor(key: String): Entry? {
        entries[key]?.let { return it }
        val fingerprint = verifiedRoutes[key]?.fingerprint ?: return null
        return entries.values.firstOrNull { it.fingerprint == fingerprint }
    }
    private fun retire(entry: Entry) {
        appContext?.let { IncomingShareNotifications.cancelRoute(it, entry.route) }
        entries.remove(entry.key)
        ++entry.generation
        entry.retry?.let { handler.removeCallbacks(it) }
        entry.retry = null
        entry.client?.stop()
        entry.client = null
    }
    private fun rememberRoute(entry: Entry) {
        if (io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.isRoute(entry.host)) return
        verifiedRoutes[entry.key] = VerifiedRoute(entry.host, entry.port, entry.fingerprint)
        while (verifiedRoutes.size > 64) verifiedRoutes.remove(verifiedRoutes.keys.first())
    }
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private const val MAX_DEVICES = 8
    private var nextRoute = 0L
    private var notificationObservers = 0

    fun beginNotifications() {
        notificationObservers++
        for (entry in entries.values) if (entry.state == State.ONLINE)
            entry.client?.sendNotificationAction(JSONObject().put("op", "sync"))
    }
    fun endNotifications() {
        notificationObservers = (notificationObservers - 1).coerceAtLeast(0)
        if (notificationObservers == 0) entries.values.forEach {
            it.notifications.clear(); it.clipboardText = null; it.clipboardImage = null; it.media = null
        }
    }
    fun clipboardSources(): List<ClipboardSource> = entries.values.filter { it.state == State.ONLINE }
        .map { ClipboardSource(it.route, it.name, it.clipboardText, it.clipboardImage, it.clipboardRevision) }
    fun clipboardSource(route: Long): ClipboardSource? = clipboardSources().firstOrNull { it.route == route }
    private var autoClipboardOwner: Any? = null
    private var autoClipboardRoute: Long? = null
    private var autoClipboardKey: String? = null
    private var autoClipboardGranted = false
    fun subscribeClipboard(route: Long, owner: Any): Boolean {
        if (CastTargetGate.shared.hasActiveMedia()) return false
        val entry = entries.values.firstOrNull { it.route == route && it.state == State.ONLINE } ?: return false
        if (autoClipboardOwner === owner && autoClipboardRoute == route) return true
        autoClipboardOwner?.let { unsubscribeClipboard(it) }
        entry.clipboardText = null; entry.clipboardImage = null
        val key = java.util.UUID.randomUUID().toString()
        if (entry.client?.sendNotificationAction(JSONObject().put("op", "clipboard_subscribe").put("key", key)) != true) return false
        autoClipboardOwner = owner; autoClipboardRoute = route
        autoClipboardKey = key; autoClipboardGranted = false
        return true
    }
    fun hasClipboardSelection(route: Long, owner: Any): Boolean = autoClipboardOwner === owner && autoClipboardRoute == route
    fun ownsClipboard(route: Long, owner: Any): Boolean = autoClipboardGranted && autoClipboardOwner === owner && autoClipboardRoute == route &&
        !CastTargetGate.shared.hasActiveMedia() && entries.values.any { it.route == route && it.state == State.ONLINE }
    fun unsubscribeClipboard(owner: Any) {
        if (autoClipboardOwner !== owner) return
        val route = autoClipboardRoute
        val key = autoClipboardKey
        autoClipboardOwner = null; autoClipboardRoute = null
        autoClipboardKey = null; autoClipboardGranted = false
        entries.values.firstOrNull { it.route == route && it.state == State.ONLINE }
            ?.client?.sendNotificationAction(JSONObject().put("op", "clipboard_unsubscribe").put("key", key ?: ""))
    }
    fun sendAutomaticClipboard(route: Long, owner: Any, text: String): Boolean = ownsClipboard(route, owner) &&
        entries.values.firstOrNull { it.route == route && it.state == State.ONLINE }?.client?.sendScopedClipboardText(text, automatic = true) == true
    fun requestClipboard(route: Long): Boolean {
        val entry = entries.values.firstOrNull { it.route == route && it.state == State.ONLINE } ?: return false
        if (entry.client?.sendNotificationAction(JSONObject().put("op", "clipboard_sync")) != true) return false
        entry.clipboardText = null
        entry.clipboardImage = null
        return true
    }
    fun mediaSources(): List<MediaSource> = entries.values.filter { it.state == State.ONLINE }
        .mapNotNull { entry -> entry.media?.takeIf { it.active }?.let { MediaSource(entry.route, entry.name, it) } }
    fun sendMediaAction(route: Long, op: String): Boolean = entries.values.firstOrNull {
        it.route == route && it.state == State.ONLINE && it.media?.active == true
    }?.client?.sendMediaAction(op) == true
    fun deviceStatus(route: Long): RemoteDeviceStatus? = entries.values.firstOrNull {
        it.route == route && it.state == State.ONLINE
    }?.deviceStatus
    fun requestDeviceStatus(route: Long): Boolean = entries.values.firstOrNull {
        it.route == route && it.state == State.ONLINE
    }?.client?.sendNotificationAction(JSONObject().put("op", "device_status")) == true
    fun sendClipboard(route: Long, text: String): Boolean =
        entries.values.firstOrNull { it.route == route && it.state == State.ONLINE }
            ?.client?.sendScopedClipboardText(text) == true
    fun openLink(route: Long, raw: String): Boolean {
        val url = SharedContentPolicy.webLink(raw) ?: return false
        return entries.values.firstOrNull { it.route == route && it.state == State.ONLINE }
            ?.client?.sendNotificationAction(JSONObject().put("op", "share_open_link").put("replyText", url)) == true
    }
    fun sendClipboardImage(route: Long, png: ByteArray): Boolean =
        entries.values.firstOrNull { it.route == route && it.state == State.ONLINE }
            ?.client?.sendScopedClipboardImage(png) == true
    fun notificationItems(): List<Notification> = entries.values
        .filter { it.state == State.ONLINE }.flatMap { entry ->
            entry.notifications.values.map { Notification(entry.route, entry.name, JSONObject(it.toString())) }
        }.sortedByDescending { it.item.optLong("postTimeMs") }.take(120)

    fun notificationAction(route: Long, key: String, op: String, text: String? = null, index: Int? = null): Boolean {
        val entry = entries.values.firstOrNull { it.route == route && it.state == State.ONLINE } ?: return false
        if (!entry.notifications.containsKey(key)) return false
        val action = JSONObject().put("op", op).put("key", key)
        text?.let { action.put("replyText", it) }
        index?.let { action.put("actionIndex", it) }
        return entry.client?.sendNotificationAction(action) == true
    }

    private fun applyNotifications(entry: Entry, event: JSONObject) {
        when (event.optString("action")) {
            "snapshot", "posted" -> {
                if (event.optString("action") == "snapshot") entry.notifications.clear()
                val items = event.optJSONArray("items")
                if (items != null) for (i in 0 until minOf(items.length(), 120)) {
                    val item = items.optJSONObject(i) ?: continue
                    val key = item.optString("key")
                    if (key.isNotBlank()) entry.notifications[key] = item
                }
                val retained = entry.notifications.values.sortedByDescending { it.optLong("postTimeMs") }.take(60)
                entry.notifications.clear()
                retained.forEach { entry.notifications[it.optString("key")] = it }
            }
            "removed" -> entry.notifications.remove(event.optString("key").ifBlank {
                event.optJSONArray("items")?.optJSONObject(0)?.optString("key").orEmpty()
            })
        }
        publish()
    }

    fun addListener(listener: () -> Unit) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
    private fun publish() { listeners.forEach { it() } }
    fun snapshot(host: String, port: Int): Snapshot? =
        entryFor(CastTargetGate.endpoint(host, port))?.let { Snapshot(it.key, it.name, it.state) }

    fun fingerprint(host: String, port: Int): String? =
        entryFor(CastTargetGate.endpoint(host, port))?.takeIf { it.state == State.ONLINE }
            ?.fingerprint?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }

    fun fileSession(host: String, port: Int, fingerprint: String): RemoteFileSession? {
        val entry = entryFor(CastTargetGate.endpoint(host, port)) ?: return null
        return entry.client?.remoteFiles?.takeIf {
            entry.state == State.ONLINE && fingerprint.isNotBlank() &&
                entry.fingerprint == fingerprint && it.isOnline()
        }
    }

    fun disconnectAll() {
        val previous = entries.values.toList()
        entries.clear()
        verifiedRoutes.clear()
        for (entry in previous) {
            appContext?.let { IncomingShareNotifications.cancelRoute(it, entry.route) }
            ++entry.generation
            entry.retry?.let { handler.removeCallbacks(it) }
            entry.client?.stop()
        }
        publish()
    }

    fun toggle(context: Context, host: String, port: Int, name: String): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val key = CastTargetGate.endpoint(host, port)
        val credential = if (io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.isRoute(host)) null else ReceiverPrefs.backgroundCredential(context, key)
        val existing = entryFor(key)
        if (existing != null) {
            // A different previously verified path may be chosen to recover
            // an offline logical device. Never tear down an online transfer to
            // switch paths automatically.
            val reconnect = existing.key != key && existing.state != State.ONLINE &&
                credential?.fingerprint == existing.fingerprint
            retire(existing)
            if (!reconnect) { publish(); return true }
        }
        if (entries.size >= MAX_DEVICES) return false
        val entry = Entry(host, port, name)
        entries[key] = entry
        connect(context.applicationContext, entry)
        return true
    }

    private fun reconnectOnVerifiedRoute(context: Context, entry: Entry) {
        // Re-check trust and ownership when the timer fires, not at disconnect.
        val candidates = verifiedRoutes.filter { (key, route) ->
            key != entry.key && entries[key] == null && route.fingerprint == entry.fingerprint &&
                ReceiverPrefs.backgroundCredential(context, key)?.fingerprint == entry.fingerprint
        }.toMutableMap()
        if (ReceiverPrefs.backgroundCredential(context, entry.key)?.fingerprint == entry.fingerprint)
            candidates[entry.key] = VerifiedRoute(entry.host, entry.port, entry.fingerprint)
        val key = entry.retryCycle.nextRoute(entry.key, candidates.keys) ?: return
        if (key == entry.key) {
            connect(context, entry)
        } else {
            val next = candidates.getValue(key)
            val replacement = Entry(next.host, next.port, entry.name, entry.retryCycle)
            replacement.fingerprint = entry.fingerprint
            retire(entry)
            entries[key] = replacement
            connect(context, replacement)
        }
    }

    private fun connect(context: Context, entry: Entry) {
        if (entries[entry.key] !== entry || entry.client != null) return
        appContext = context.applicationContext
        entry.retry?.let { handler.removeCallbacks(it) }
        entry.retry = null
        entry.state = State.CONNECTING
        val generation = ++entry.generation
        entry.route = ++nextRoute
        entry.notifications.clear()
        entry.clipboardText = null
        entry.clipboardImage = null
        entry.media = null
        entry.deviceStatus = null
        entry.incomingShares.clear()
        val usb = io.github.lengsukq.opaldesk.net.UsbAdbForwardRoutes.isRoute(entry.host)
        val credential = if (usb) null else ReceiverPrefs.backgroundCredential(context, entry.key)
        val token = credential?.token.orEmpty()
        if (entry.fingerprint.isEmpty()) entry.fingerprint = credential?.fingerprint.orEmpty()
        entry.trusted = credential != null
        val boundNetwork = if (!usb && ReceiverPrefs.isUsbTetherEnabled(context))
            UsbTetherDiscovery.resolveBoundNetworkForHost(entry.host) else null
        fun current() = entries[entry.key] === entry && entry.generation == generation
        val client = OpalCastClient(
            host = entry.host, port = entry.port, savedAuthToken = token,
            clientId = ReceiverPrefs.getOrCreateClientId(context),
            reqWidth = 720, reqHeight = 1280, reqDpi = 240, reqFps = 30,
            sessionRole = OpalCastClient.SESSION_ROLE_COMPANION, audioEnabled = false,
            targetNetwork = boundNetwork, pinContext = context,
            expectedDeviceFingerprint = entry.fingerprint,
            listener = object : OpalCastClient.Listener {
                override fun onAuthenticated(peerName: String, authToken: String, permanent: Boolean, certFingerprint: String) {
                    handler.post {
                        if (!current()) return@post
                        if (!certFingerprint.matches(Regex("[0-9a-f]{64}")) ||
                            (entry.fingerprint.isNotEmpty() && entry.fingerprint != certFingerprint)) {
                            entry.trusted = false
                            verifiedRoutes.remove(entry.key)
                            if (!usb) ReceiverPrefs.clearBackgroundCredential(context, entry.key)
                            entry.state = State.FAILED
                            entry.client?.stop()
                            publish()
                            return@post
                        }
                        entry.fingerprint = certFingerprint
                        entry.name = peerName.ifBlank { entry.name }
                        entry.trusted = !usb && permanent && (authToken.isNotBlank() || token.isNotBlank())
                        if (entry.trusted) ReceiverPrefs.saveBackgroundCredential(
                            context, entry.key, certFingerprint, authToken.ifBlank { token })
                        rememberRoute(entry)
                        val duplicate = entries.values.firstOrNull {
                            it !== entry && it.fingerprint == certFingerprint && it.state == State.ONLINE
                        }
                        if (duplicate != null) {
                            // The existing authenticated socket owns all active
                            // transfers. Alias this verified route, retire only
                            // the redundant socket and invalidate its callbacks.
                            retire(entry)
                            publish()
                            return@post
                        }
                        entries.values.filter { it !== entry && it.fingerprint == certFingerprint }
                            .toList().forEach(::retire)
                        entry.state = State.ONLINE
                        entry.retryCycle.reset()
                        entry.client?.sendNotificationAction(JSONObject().put("op", "share_ready"))
                        if (notificationObservers > 0)
                            entry.client?.sendNotificationAction(JSONObject().put("op", "sync"))
                        publish()
                    }
                }
                override fun onVideoSizeChanged(width: Int, height: Int, fps: Int) = Unit
                override fun onDeviceStatus(payload: JSONObject) {
                    val status = RemoteDeviceStatus.decode(payload) ?: return
                    handler.post {
                        if (current() && entry.state == State.ONLINE && entry.deviceStatus != status) {
                            entry.deviceStatus = status
                            publish()
                        }
                    }
                }
                override fun onMediaState(payload: ByteArray) {
                    val media = RemoteMediaState.decode(payload) ?: return
                    handler.post {
                        if (current() && entry.state == State.ONLINE && notificationObservers > 0 && entry.media != media) {
                            entry.media = media
                            publish()
                        }
                    }
                }
                override fun onNotificationEvent(payload: ByteArray) {
                    val event = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return
                    handler.post {
                        if (!current() || entry.state != State.ONLINE) return@post
                        if (event.optString("action") == "clipboard_subscription") {
                            if (entry.route == autoClipboardRoute && event.optString("key") == autoClipboardKey) {
                                autoClipboardGranted = event.optBoolean("active", false)
                                if (!autoClipboardGranted) { autoClipboardOwner = null; autoClipboardRoute = null; autoClipboardKey = null }
                                publish()
                            }
                        } else if (event.optString("action") in listOf("file_offer", "link_offer")) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            val invitation = HostFileInvitation.decode(event, now) ?: return@post
                            entry.incomingShares.entries.removeAll { !it.value.isLive(now) }
                            if (entry.incomingShares.size < 8 && !entry.incomingShares.containsKey(invitation.id)) {
                                entry.incomingShares[invitation.id] = invitation
                                IncomingShareNotifications.show(context, processEpoch, entry.route, entry.name, invitation)
                                handler.postDelayed({
                                    if (current() && entry.incomingShares[invitation.id] === invitation) {
                                        entry.incomingShares.remove(invitation.id)
                                        IncomingShareNotifications.cancel(context, entry.route, invitation.id); publish()
                                    }
                                }, invitation.expiresAt - now)
                                publish()
                            }
                        } else if (notificationObservers > 0) applyNotifications(entry, event)
                    }
                }
                override fun onClipboardText(text: String) {
                    handler.post {
                        if (current() && entry.state == State.ONLINE && notificationObservers > 0) {
                            entry.clipboardText = text.takeIf { it.isNotEmpty() }
                            entry.clipboardImage = null
                            entry.clipboardRevision++
                            publish()
                        }
                    }
                }
                override fun onClipboardImage(png: ByteArray) {
                    handler.post {
                        if (current() && entry.state == State.ONLINE && notificationObservers > 0) {
                            entry.clipboardImage = png
                            entry.clipboardText = null
                            entry.clipboardRevision++
                            publish()
                        }
                    }
                }
                override fun onAuthenticationRejected(message: String) {
                    handler.post {
                        if (!current()) return@post
                        entry.trusted = false
                        verifiedRoutes.remove(entry.key)
                        if (!usb) ReceiverPrefs.clearBackgroundCredential(context, entry.key)
                        entry.state = State.FAILED
                        publish()
                    }
                }
                override fun onError(message: String) {
                    handler.post {
                        if (!current()) return@post
                        entry.state = State.FAILED
                        publish()
                    }
                }
                override fun onDisconnected(reason: String) {
                    handler.post {
                        if (!current()) return@post
                        // Retire this session before publishing or scheduling retry.
                        // A late callback from its worker must not revive the entry.
                        val retiredGeneration = ++entry.generation
                        entry.client = null
                        entry.notifications.clear()
                        entry.clipboardText = null
                        entry.clipboardImage = null
                        entry.media = null
                        entry.deviceStatus = null
                        entry.incomingShares.clear()
                        IncomingShareNotifications.cancelRoute(context, entry.route)
                        if (entry.state != State.FAILED) entry.state = State.OFFLINE
                        // Do not repeatedly request approval from an untrusted or rejected peer.
                        val delay = if (entry.trusted) entry.retryCycle.nextDelayMillis() else null
                        if (delay != null) {
                            val retry = Runnable {
                                if (entries[entry.key] === entry && entry.generation == retiredGeneration) {
                                    reconnectOnVerifiedRoute(context, entry)
                                }
                            }
                            entry.retry = retry
                            handler.postDelayed(retry, delay)
                        }
                        publish()
                    }
                }
            },
        )
        entry.client = client
        publish()
        client.start()
    }
}
