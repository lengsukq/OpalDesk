package io.github.lengsukq.opalcast.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.*
import io.github.lengsukq.opalcast.R
import io.github.lengsukq.opalcast.net.BackgroundDevicePool
import io.github.lengsukq.opalcast.net.ClipboardPng
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/** Notification actions use the immutable route captured when the row was
 * rendered. A reconnect invalidates all previously displayed action handles. */
class DeviceNotificationsActivity : Activity() {
    private lateinit var list: ListView
    private var items = emptyList<BackgroundDevicePool.Notification>()
    private val listener: () -> Unit = { render() }
    private val imageWorker = Executors.newSingleThreadExecutor()
    private var pendingImageRoute: Long? = null
    private var statusDialog: AlertDialog? = null
    private var statusRoute: Long? = null
    private lateinit var incomingShareButton: TextView
    private var autoClipboardRoute: Long? = null
    private val clipboardOwner = Any()
    private var lastLocalText: String? = null
    private var lastLocalTimestamp = -1L
    private var lastRemoteRevision = -1L
    private var applyingRemote = false
    private val localClipboard by lazy { getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { syncLocalClipboard() }
    private fun canAutoSync() = hasWindowFocus() && !io.github.lengsukq.opalcast.net.CastTargetGate.shared.hasActiveMedia()
    private fun currentLocalText(): String? = runCatching {
        localClipboard.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()
    }.getOrNull()
    private fun currentTimestamp(): Long = if (android.os.Build.VERSION.SDK_INT >= 26)
        runCatching { localClipboard.primaryClipDescription?.timestamp ?: -1L }.getOrDefault(-1L) else -1L
    private fun stopAutoClipboard(clearSelection: Boolean = true) {
        BackgroundDevicePool.unsubscribeClipboard(clipboardOwner)
        if (clearSelection) autoClipboardRoute = null
    }
    private fun startAutoClipboard() {
        val route = autoClipboardRoute ?: return
        if (!canAutoSync()) return
        lastLocalText = currentLocalText(); lastLocalTimestamp = currentTimestamp()
        lastRemoteRevision = BackgroundDevicePool.clipboardSource(route)?.revision ?: -1L
        if (!BackgroundDevicePool.subscribeClipboard(route, clipboardOwner)) autoClipboardRoute = null
    }
    private fun syncLocalClipboard() {
        val route = autoClipboardRoute ?: return
        if (applyingRemote || !canAutoSync() || !BackgroundDevicePool.ownsClipboard(route, clipboardOwner)) return
        val text = currentLocalText() ?: return
        val timestamp = currentTimestamp()
        if (text == lastLocalText && (timestamp < 0 || timestamp == lastLocalTimestamp)) return
        if (io.github.lengsukq.opalcast.net.SharedContentPolicy.validText(text) && BackgroundDevicePool.sendAutomaticClipboard(route, clipboardOwner, text)) {
            lastLocalText = text; lastLocalTimestamp = timestamp
        }
    }
    private fun syncRemoteClipboard() {
        val route = autoClipboardRoute ?: return
        if (!canAutoSync() || !BackgroundDevicePool.ownsClipboard(route, clipboardOwner)) {
            if (BackgroundDevicePool.clipboardSource(route) == null || io.github.lengsukq.opalcast.net.CastTargetGate.shared.hasActiveMedia() || (canAutoSync() && !BackgroundDevicePool.hasClipboardSelection(route, clipboardOwner))) stopAutoClipboard()
            return
        }
        val source = BackgroundDevicePool.clipboardSource(route) ?: run { stopAutoClipboard(); return }
        if (source.revision == lastRemoteRevision) return
        lastRemoteRevision = source.revision
        val text = source.text ?: return
        if (text == currentLocalText()) return
        applyingRemote = true
        try {
            localClipboard.setPrimaryClip(ClipData.newPlainText(source.device, text))
            lastLocalText = text; lastLocalTimestamp = currentTimestamp()
        } catch (_: RuntimeException) { } finally { applyingRemote = false }
    }
    private fun chooseAutoClipboard() {
        val sources = BackgroundDevicePool.clipboardSources()
        AlertDialog.Builder(this).setTitle(R.string.device_clipboard_auto)
            .setItems((listOf(getString(R.string.device_clipboard_auto_off)) + sources.map { it.device }).toTypedArray()) { _, i ->
                stopAutoClipboard()
                autoClipboardRoute = if (i == 0) null else sources[i - 1].route
                startAutoClipboard()
            }.show()
    }
    private val stableIds = linkedMapOf<Pair<Long, String>, Long>()
    private var nextStableId = 0L
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getString("clipboardRouteEpoch") == BackgroundDevicePool.processEpoch &&
            savedInstanceState.containsKey("clipboardRoute")) {
            pendingImageRoute = savedInstanceState.getLong("clipboardRoute")
        }
        val pal = OpalCastTheme.resolve(this)
        val dp = { v: Int -> OpalCastTheme.dp(this, v) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = OpalCastTheme.ambientCanvasBackground(this@DeviceNotificationsActivity, pal)
        }
        val headerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = OpalCastTheme.homeSurface(this@DeviceNotificationsActivity, pal)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        headerCard.addView(TextView(this).apply {
            text = getString(R.string.device_notifications)
            textSize = 20f; setTextColor(pal.inkPrimary)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        })
        headerCard.addView(TextView(this).apply {
            text = getString(R.string.device_notifications_hint)
            setTextColor(pal.inkSecondary); textSize = 12.5f
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        headerCard.addView(OpalCastTheme.buildPillButton(this, getString(R.string.device_clipboard), pal.chipBg, pal.inkPrimary, pal.border) {
            chooseClipboardSource()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        headerCard.addView(OpalCastTheme.buildPillButton(this, getString(R.string.device_clipboard_auto), pal.chipBg, pal.inkPrimary, pal.border) {
            chooseAutoClipboard()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        headerCard.addView(OpalCastTheme.buildPillButton(this, getString(R.string.device_media), pal.chipBg, pal.inkPrimary, pal.border) {
            chooseMediaSource()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        headerCard.addView(OpalCastTheme.buildPillButton(this, getString(R.string.device_status_title), pal.chipBg, pal.inkPrimary, pal.border) {
            chooseDeviceStatus()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        incomingShareButton = OpalCastTheme.buildPillButton(this, getString(R.string.incoming_shares), pal.chipBg, pal.inkPrimary, pal.border) {
            chooseIncomingShare()
        }
        headerCard.addView(incomingShareButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        root.addView(headerCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        list = ListView(this).apply {
            divider = null
            dividerHeight = dp(10)
            clipToPadding = false
            setPadding(0, dp(2), 0, dp(12))
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        list.setOnItemClickListener { _, _, position, _ -> items.getOrNull(position)?.let { actions(it) } }
        setContentView(root)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        pendingImageRoute?.let {
            outState.putLong("clipboardRoute", it)
            outState.putString("clipboardRouteEpoch", BackgroundDevicePool.processEpoch)
        }
        super.onSaveInstanceState(outState)
    }
    @Deprecated("Android document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_PNG) return
        val route = pendingImageRoute
        pendingImageRoute = null
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK || route == null) return
        imageWorker.execute {
            val png = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    val result = ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        require(n <= ClipboardPng.MAX_BYTES - result.size())
                        result.write(buffer, 0, n)
                    }
                    result.toByteArray().also { require(ClipboardPng.valid(it)) }
                }
            }.getOrNull()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (png == null || !BackgroundDevicePool.sendClipboardImage(route, png))
                    Toast.makeText(this, R.string.device_clipboard_image_invalid, Toast.LENGTH_SHORT).show()
            }
        }
    }
    override fun onDestroy() {
        statusDialog?.dismiss()
        imageWorker.shutdownNow()
        super.onDestroy()
    }
    companion object { private const val PICK_PNG = 7121 }
    private fun chooseIncomingShare() {
        val items = BackgroundDevicePool.incomingShares()
        if (items.isEmpty()) { Toast.makeText(this, R.string.incoming_shares_empty, Toast.LENGTH_SHORT).show(); return }
        AlertDialog.Builder(this).setTitle(R.string.incoming_shares)
            .setItems(items.map { "${it.device} · ${it.invitation.url ?: it.invitation.name}" }.toTypedArray()) { _, index ->
                val item = items[index]
                startActivity(Intent(this, ReceiveHostShareActivity::class.java).apply {
                    putExtra("epoch", BackgroundDevicePool.processEpoch); putExtra("route", item.route); putExtra("id", item.invitation.id)
                })
            }.show()
    }
    private fun statusMessage(route: Long): String {
        val status = BackgroundDevicePool.deviceStatus(route)
            ?: return getString(R.string.device_status_unavailable)
        val unknown = getString(R.string.device_status_unknown)
        val battery = if (status.battery >= 0) "${status.battery}%" else unknown
        val charging = when (status.charging) {
            1 -> getString(R.string.device_status_charging)
            0 -> getString(R.string.device_status_not_charging)
            else -> unknown
        }
        val network = when (status.network) {
            "wifi" -> "Wi-Fi"
            "ethernet" -> getString(R.string.device_status_ethernet)
            "cellular" -> getString(R.string.device_status_cellular)
            "vpn" -> "VPN"
            else -> unknown
        }
        val storage = if (status.storageFree >= 0) {
            android.text.format.Formatter.formatFileSize(this, status.storageFree) + " / " +
                android.text.format.Formatter.formatFileSize(this, status.storageTotal)
        } else unknown
        return getString(R.string.device_status_summary, battery, charging, network, storage)
    }

    private fun chooseDeviceStatus() {
        val sources = BackgroundDevicePool.shareTargets()
        if (sources.isEmpty()) { Toast.makeText(this, R.string.remote_files_offline, Toast.LENGTH_SHORT).show(); return }
        AlertDialog.Builder(this).setTitle(R.string.device_status_title)
            .setItems(sources.map { "${it.file.name} · ${it.file.fingerprint.takeLast(8)}" }.toTypedArray()) { _, index ->
                val source = sources[index]
                statusRoute = source.route
                statusDialog = AlertDialog.Builder(this).setTitle(source.file.name)
                    .setMessage(statusMessage(source.route))
                    .setPositiveButton(R.string.remote_files_refresh, null)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setOnDismissListener { statusRoute = null; statusDialog = null }.show()
                statusDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                    if (!BackgroundDevicePool.requestDeviceStatus(source.route))
                        Toast.makeText(this, R.string.remote_files_offline, Toast.LENGTH_SHORT).show()
                }
                BackgroundDevicePool.requestDeviceStatus(source.route)
            }.show()
    }
    private fun chooseMediaSource() {
        val sources = BackgroundDevicePool.mediaSources()
        if (sources.isEmpty()) {
            Toast.makeText(this, R.string.device_media_empty, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.device_media)
            .setItems(sources.map { "${it.device} · ${it.media.title.ifBlank { it.media.appLabel }}" }.toTypedArray()) { _, index ->
                val source = sources[index]
                val labels = arrayOf(getString(R.string.device_media_previous), getString(R.string.device_media_play),
                    getString(R.string.device_media_pause), getString(R.string.device_media_next))
                val ops = arrayOf("previous", "play", "pause", "next")
                AlertDialog.Builder(this).setTitle(source.device)
                    .setItems(labels) { _, action ->
                        if (!BackgroundDevicePool.sendMediaAction(source.route, ops[action]))
                            Toast.makeText(this, R.string.remote_files_offline, Toast.LENGTH_SHORT).show()
                    }.show()
            }.show()
    }
    private fun chooseClipboardSource() {
        stopAutoClipboard()
        val sources = BackgroundDevicePool.clipboardSources()
        if (sources.isEmpty()) {
            Toast.makeText(this, R.string.remote_files_offline, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.device_clipboard)
            .setItems(sources.map { it.device }.toTypedArray()) { _, index ->
                val route = sources[index].route
                BackgroundDevicePool.requestClipboard(route)
                AlertDialog.Builder(this).setTitle(sources[index].device)
                    .setItems(arrayOf(getString(R.string.device_clipboard_receive), getString(R.string.device_clipboard_send),
                        getString(R.string.device_clipboard_receive_image), getString(R.string.device_clipboard_send_image))) { _, operation ->
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val source = BackgroundDevicePool.clipboardSource(route)
                        if (source == null) {
                            Toast.makeText(this, R.string.remote_files_offline, Toast.LENGTH_SHORT).show()
                        } else if (operation == 0) {
                            val text = source.text
                            if (text == null) Toast.makeText(this, R.string.device_clipboard_empty, Toast.LENGTH_SHORT).show()
                            else clipboard.setPrimaryClip(ClipData.newPlainText(source.device, text))
                        } else if (operation == 1) {
                            val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
                            if (!BackgroundDevicePool.sendClipboard(route, text))
                                Toast.makeText(this, R.string.device_clipboard_empty, Toast.LENGTH_SHORT).show()
                        } else if (operation == 2) {
                            val png = source.png
                            if (png == null) {
                                Toast.makeText(this, R.string.device_clipboard_empty, Toast.LENGTH_SHORT).show()
                            } else imageWorker.execute {
                                val uri = runCatching { ClipboardImageProvider.publish(applicationContext, png) }.getOrNull()
                                runOnUiThread {
                                    if (isDestroyed || isFinishing) return@runOnUiThread
                                    if (uri == null || BackgroundDevicePool.clipboardSource(route) == null)
                                        Toast.makeText(this, R.string.device_clipboard_empty, Toast.LENGTH_SHORT).show()
                                    else clipboard.setPrimaryClip(ClipData.newUri(contentResolver, source.device, uri))
                                }
                            }
                        } else {
                            pendingImageRoute = route
                            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE); type = "image/png"
                            }, PICK_PNG)
                        }
                    }.show()
            }.show()
    }
    override fun onStart() {
        super.onStart()
        localClipboard.addPrimaryClipChangedListener(clipListener)
        BackgroundDevicePool.addListener(listener)
        BackgroundDevicePool.beginNotifications()
        render()
    }
    override fun onStop() {
        stopAutoClipboard()
        localClipboard.removePrimaryClipChangedListener(clipListener)
        BackgroundDevicePool.removeListener(listener)
        BackgroundDevicePool.endNotifications()
        super.onStop()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) startAutoClipboard() else stopAutoClipboard(clearSelection = false)
    }
    private fun render() {
        syncRemoteClipboard()
        incomingShareButton.text = "${getString(R.string.incoming_shares)} (${BackgroundDevicePool.incomingShares().size})"
        statusRoute?.let { statusDialog?.setMessage(statusMessage(it)) }
        val latest = BackgroundDevicePool.notificationItems()
        fun identity(row: BackgroundDevicePool.Notification) = row.route to row.item.optString("key")
        if (items.size == latest.size && items.zip(latest).all { (a, b) ->
                identity(a) == identity(b) && a.device == b.device && a.item.toString() == b.item.toString()
            } && list.adapter != null) return
        items = latest
        stableIds.keys.retainAll(items.map(::identity).toSet())
        items.forEach { stableIds.getOrPut(identity(it)) { ++nextStableId } }
        (list.adapter as? BaseAdapter)?.let { it.notifyDataSetChanged(); return }
        val pal = OpalCastTheme.resolve(this)
        val dp = { v: Int -> OpalCastTheme.dp(this, v) }
        list.adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun hasStableIds() = true
            override fun getItemId(position: Int) = stableIds[identity(items[position])] ?: -1L
            override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val row = items[position]
                val item = row.item
                val card = (convertView as? LinearLayout) ?: LinearLayout(this@DeviceNotificationsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = OpalCastTheme.homeSurface(this@DeviceNotificationsActivity, pal, interactive = true)
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                }
                card.removeAllViews()
                card.addView(OpalCastTheme.buildBadge(
                    this@DeviceNotificationsActivity,
                    row.device + " · " + item.optString("appLabel", item.optString("pkg")),
                    pal.accentSoft, pal.accent, pal.accentBorder,
                ), LinearLayout.LayoutParams(-2, -2))
                val title = item.optString("title")
                if (title.isNotBlank()) {
                    card.addView(TextView(this@DeviceNotificationsActivity).apply {
                        text = title; setTextColor(pal.inkPrimary); textSize = 14.5f
                        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
                }
                val text = item.optString("text")
                if (text.isNotBlank()) {
                    card.addView(TextView(this@DeviceNotificationsActivity).apply {
                        this.text = text; setTextColor(pal.inkSecondary); textSize = 13f
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
                }
                return card
            }
        }
    }
    private fun actions(row: BackgroundDevicePool.Notification) {
        val item = row.item
        val key = item.optString("key")
        val labels = mutableListOf<String>()
        val handlers = mutableListOf<() -> Unit>()
        fun action(label: String, handler: () -> Unit) { labels.add(label); handlers.add(handler) }
        fun send(op: String, text: String? = null, index: Int? = null) {
            if (!BackgroundDevicePool.notificationAction(row.route, key, op, text, index))
                Toast.makeText(this, R.string.remote_files_offline, Toast.LENGTH_SHORT).show()
        }
        if (item.optBoolean("clearable", true)) action(getString(R.string.device_notification_dismiss)) { send("dismiss") }
        val code = item.optString("otpCode")
        if (code.isNotBlank()) action(getString(R.string.device_notification_copy)) {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText(row.device, code))
        }
        val remoteActions = item.optJSONArray("actions")
        if (remoteActions != null) for (i in 0 until minOf(remoteActions.length(), 3)) {
            val remote = remoteActions.optJSONObject(i) ?: continue
            val label = remote.optString("label")
            if (label.isNotBlank()) action(label) { send("invoke_action", index = remote.optInt("index", i)) }
        }
        if (item.optBoolean("canReply")) action(getString(R.string.device_notification_reply)) {
            val edit = EditText(this)
            AlertDialog.Builder(this).setTitle(row.device).setView(edit)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val text = edit.text.toString().trim()
                    if (text.isNotEmpty()) send("reply", text = text)
                }.show()
        }
        if (labels.isEmpty()) return
        AlertDialog.Builder(this).setTitle(row.device).setItems(labels.toTypedArray()) { _, i -> handlers[i]() }.show()
    }
}
