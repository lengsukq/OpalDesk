package io.github.lengsukq.opalcast.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.*
import io.github.lengsukq.opalcast.R
import io.github.lengsukq.opalcast.net.BackgroundDevicePool
import io.github.lengsukq.opalcast.net.RemoteFileSession
import org.json.JSONObject
import java.io.File
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors

/** An independent document-style file workspace. Every operation captures the
 * original fingerprint and session, including system document-picker returns. */
class RemoteFilesActivity : Activity() {
    private lateinit var host: String
    private var port = 19878
    private lateinit var fingerprint: String
    private lateinit var peerName: String
    private var path = "/sdcard"
    private var entries = emptyList<RemoteFileSession.Entry>()
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var titleLabel: TextView
    private lateinit var pathLabel: TextView
    private lateinit var statusLabel: TextView
    private lateinit var list: ListView
    private lateinit var retry: TextView
    private lateinit var discard: TextView
    private lateinit var upload: TextView
    private lateinit var queueButton: TextView
    private var localBusy = false
    private var busy: Boolean
        get() = localBusy || (::fingerprint.isInitialized && RemoteTransferOverview.isRunning(fingerprint))
        set(value) { localBusy = value }
    private lateinit var cancel: TextView
    private var visible = false
    private var job: JSONObject? = null
    private val queue = mutableListOf<JSONObject>()
    private var saveJobId: String? = null
    private var uploadDirectory = "/sdcard"
    private val transferDir by lazy { File(filesDir, "remote-transfers").apply { mkdirs() } }
    private val connectionListener: () -> Unit = { renderStatus() }
    private val transferListener: (String) -> Unit = { key ->
        if (key == fingerprint && !isDestroyed) {
            val previous = job?.optString("id")
            val wasReady = job?.optBoolean("ready") == true
            reloadJobs(previous)
            renderStatus()
            if (visible && !wasReady && job?.optString("id") == previous && job?.optBoolean("ready") == true && saveJobId == null)
                job?.let { chooseDestination(it) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        host = intent.getStringExtra("host").orEmpty()
        port = intent.getIntExtra("port", 19878)
        fingerprint = intent.getStringExtra("fingerprint").orEmpty()
        peerName = intent.getStringExtra("name").orEmpty()
        if (host.isBlank() || !fingerprint.matches(Regex("[0-9a-fA-F]{64}"))) { finish(); return }
        path = savedInstanceState?.getString("path") ?: "/sdcard"
        uploadDirectory = savedInstanceState?.getString("uploadDirectory") ?: path
        saveJobId = savedInstanceState?.getString("saveJobId")
        reloadJobs(savedInstanceState?.getString("selectedJobId") ?: intent.getStringExtra("jobId"))
        val pal = OpalCastTheme.resolve(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = OpalCastTheme.ambientCanvasBackground(this@RemoteFilesActivity, pal)
        }
        val headerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = OpalCastTheme.homeSurface(this@RemoteFilesActivity, pal)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        titleLabel = TextView(this).apply {
            text = peerName; textSize = 20f; setTextColor(pal.inkPrimary)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        }
        headerCard.addView(titleLabel)
        pathLabel = TextView(this).apply { setTextColor(pal.inkSecondary); textSize = 12.5f }
        headerCard.addView(pathLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun action(label: Int, callback: () -> Unit): TextView =
            OpalCastTheme.buildPillButton(this, getString(label), pal.chipBg, pal.inkPrimary, pal.border, onClick = callback)
        fun rowMargins(view: TextView) = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) }.also { view.layoutParams = it }
        bar.addView(action(R.string.remote_files_up) { if (!busy && path != "/sdcard") navigate(path.substringBeforeLast('/').ifEmpty { "/sdcard" }) }.also { rowMargins(it) })
        bar.addView(action(R.string.remote_files_refresh) { refresh() }.also { rowMargins(it) })
        bar.addView(action(R.string.remote_files_folder) { if (!busy) promptName(null) }.also { rowMargins(it) })
        upload = action(R.string.remote_files_upload) {
            if (!busy && queue.size < MAX_JOBS && session() != null) {
                uploadDirectory = path
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }, PICK_UPLOAD)
            }
        }.also { rowMargins(it) }
        bar.addView(upload)
        bar.addView(action(R.string.remote_files_paste) {
            val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = runCatching { clipboard.primaryClip }.getOrNull()
            if (clip != null) acceptLocalClip(clip, null)
        }.also { rowMargins(it) })
        headerCard.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        statusLabel = TextView(this).apply { setTextColor(pal.inkSecondary); textSize = 12.5f }
        headerCard.addView(statusLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val jobs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        retry = action(R.string.remote_files_retry) { if (!busy) resumeJob() }.also { rowMargins(it) }
        discard = action(R.string.remote_files_discard) { if (!busy) discardJob() }.also { rowMargins(it) }
        queueButton = action(R.string.remote_files_queue) { if (!busy) showQueue() }.also { rowMargins(it) }
        cancel = action(android.R.string.cancel) { RemoteTransferOverview.cancel(fingerprint) }.also { rowMargins(it) }
        jobs.addView(queueButton); jobs.addView(retry); jobs.addView(discard); jobs.addView(cancel)
        headerCard.addView(jobs, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        root.addView(headerCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        list = ListView(this).apply {
            divider = null
            dividerHeight = dp(10)
            clipToPadding = false
            setPadding(0, dp(2), 0, dp(12))
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        list.setOnDragListener { _, event ->
            when (event.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> !busy && android.os.Build.VERSION.SDK_INT >= 24
                android.view.DragEvent.ACTION_DROP -> {
                    if (android.os.Build.VERSION.SDK_INT < 24 || busy || event.clipData == null) false
                    else {
                        val permission = requestDragAndDropPermissions(event)
                        acceptLocalClip(event.clipData, permission?.let { Closeable { it.release() } })
                    }
                }
                else -> true
            }
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            if (!busy) entries.getOrNull(pos)?.let { entry ->
                if (entry.directory) navigate(entry.path)
                else if (queue.size < MAX_JOBS) {
                    val startNow = queue.isEmpty()
                    val existing = queue.firstOrNull { it.optString("kind") == "download" &&
                        it.optString("path") == entry.path && it.optLong("size") == entry.size &&
                        it.optLong("modifiedMs",-1) == entry.modifiedMs }
                    if (existing != null) { job = existing; renderStatus(); return@setOnItemClickListener }
                    persist(JSONObject().put("kind", "download").put("path", entry.path)
                        .put("name", entry.name).put("size", entry.size)
                        .put("modifiedMs", entry.modifiedMs)
                        .put("id", UUID.randomUUID().toString()))
                    if (startNow) resumeJob()
                }
            }
        }
        list.setOnItemLongClickListener { _, _, pos, _ ->
            if (busy) return@setOnItemLongClickListener true
            val entry = entries.getOrNull(pos) ?: return@setOnItemLongClickListener true
            AlertDialog.Builder(this).setTitle(entry.name)
                .setItems(arrayOf(getString(R.string.remote_files_rename), getString(R.string.remote_files_delete))) { _, which ->
                    if (which == 0) promptName(entry)
                    else AlertDialog.Builder(this).setMessage(getString(R.string.remote_files_delete_confirm, entry.name))
                        .setPositiveButton(android.R.string.ok) { _, _ -> mutate { it.delete(entry.path) } }
                        .setNegativeButton(android.R.string.cancel, null).show()
                }.show()
            true
        }
        setContentView(root)
        BackgroundDevicePool.addListener(connectionListener)
        RemoteTransferOverview.addListener(transferListener)
        renderStatus()
        if (!handleShareIntent(intent)) refresh()
    }
    /** All transient URI sources are copied into the private existing job store before a
     * grant can disappear. The same upload queue, token, history and retry path then owns them. */
    private fun acceptLocalClip(clip: android.content.ClipData, permission: Closeable?, directory: String = path): Boolean {
        if (busy || clip.itemCount !in 1..16) { permission?.close(); return false }
        val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }.distinct()
        if (uris.isEmpty() || uris.any { it.scheme != "content" } || queue.size + uris.size > MAX_JOBS) { permission?.close(); return false }
        val lease = BackgroundDevicePool.bulkTransferGate.acquire(fingerprint) ?: run { permission?.close(); return false }
        val staged = mutableListOf<Pair<File, JSONObject>>()
        val resources = Closeable { try { permission?.close() } finally { lease.close() } }
        busy = true; renderStatus(); statusLabel.text = getString(R.string.remote_files_working)
        val runnable = LeasedJob(resources) { release ->
            val result = runCatching { synchronized(STAGING_LOCK) {
                var totalStaged = transferDir.listFiles()?.filter { it.name.endsWith(".upload") }?.sumOf { it.length() } ?: 0L
                for (uri in uris) {
                    if (Thread.currentThread().isInterrupted) throw IOException("Cancelled")
                    val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                    val safe = io.github.lengsukq.opalcast.net.SharedContentPolicy.destination(name)?.substringAfterLast('/')
                        ?: throw IOException("Invalid file name")
                    val id = UUID.randomUUID().toString()
                    val file = File(transferDir, "$id.upload")
                    val record = JSONObject().put("kind", "upload").put("id", id).put("name", safe)
                        .put("path", "$directory/$safe").put("staged", true).put("token", RemoteFileSession.newToken())
                    staged.add(file to record)
                    contentResolver.openInputStream(uri)?.use { input ->
                        file.outputStream().use { output ->
                            val buf = ByteArray(256 * 1024); var bytes = 0L
                            while (true) {
                                if (Thread.currentThread().isInterrupted) throw IOException("Cancelled")
                                val count = input.read(buf); if (count < 0) break
                                bytes += count; totalStaged += count
                                if (bytes > 512L * 1024 * 1024 || totalStaged > 1024L * 1024 * 1024) throw IOException("Local staging limit exceeded")
                                output.write(buf, 0, count)
                            }
                            record.put("size", bytes)
                        }
                    } ?: throw IOException("Source unavailable")
                }
            } }
            release()
            runOnUiThread {
                if (isDestroyed || isFinishing || result.isFailure) {
                    staged.forEach { it.first.delete() }
                    if (!isDestroyed && !isFinishing) {
                        busy = false; renderStatus(); statusLabel.text = result.exceptionOrNull()?.message ?: getString(R.string.remote_files_failed)
                    }
                    return@runOnUiThread
                }
                reloadJobs()
                val startNow = queue.isEmpty()
                for ((file, record) in staged) if (!persist(record)) file.delete()
                busy = false
                if (startNow) { job = queue.firstOrNull(); resumeJob() } else renderStatus()
            }
        }
        try { worker.execute(runnable) } catch (_: RuntimeException) {
            runnable.cancelPending(); busy = false; renderStatus(); return false
        }
        return true
    }
    private fun handleShareIntent(source: Intent): Boolean {
        val clip = source.clipData
        val directory = source.getStringExtra("shareDirectory")
        if (clip != null && directory == "/sdcard/Download") {
            source.clipData = null; source.removeExtra("shareDirectory")
            if (!acceptLocalClip(clip, null, directory)) Toast.makeText(this, R.string.remote_files_transfer_busy, Toast.LENGTH_SHORT).show()
            return true
        }
        val id = source.getStringExtra("offerId") ?: return false
        val epoch = source.getStringExtra("offerEpoch"); val route = source.getLongExtra("offerRoute", -1)
        source.removeExtra("offerId"); source.removeExtra("offerEpoch"); source.removeExtra("offerRoute")
        val offer = if (epoch == BackgroundDevicePool.processEpoch) BackgroundDevicePool.incomingShare(route, id) else null
        if (offer == null || offer.fingerprint != fingerprint || offer.invitation.url != null || busy) {
            Toast.makeText(this, R.string.remote_files_offline, Toast.LENGTH_SHORT).show(); return true
        }
        val existing = queue.firstOrNull { it.optString("offerId") == id && it.optString("offerEpoch") == epoch && it.optLong("offerRoute") == route }
        if (existing != null) { job = existing; resumeJob(); return true }
        if (queue.size >= MAX_JOBS) { Toast.makeText(this, R.string.remote_files_transfer_busy, Toast.LENGTH_SHORT).show(); return true }
        persist(JSONObject().put("kind", "download").put("path", offer.invitation.path).put("name", offer.invitation.name)
            .put("size", offer.invitation.size).put("offerId", id).put("offerEpoch", epoch).put("offerRoute", route))
        resumeJob()
        return true
    }
    private fun dp(value: Int) = OpalCastTheme.dp(this, value)
    private fun session(): RemoteFileSession? {
        val target = BackgroundDevicePool.fileTarget(fingerprint) ?: return null
        return BackgroundDevicePool.fileSession(target.host,target.port,target.fingerprint)
    }
    private fun reloadJobs(preferred: String? = job?.optString("id")) {
        queue.clear()
        queue.addAll(RemoteTransferOverview.loadJobs(this, fingerprint))
        job = queue.firstOrNull { it.optString("id") == preferred } ?: queue.firstOrNull()
    }
    private fun persist(next: JSONObject): Boolean {
        next.put("device", peerName).put("host", host).put("port", port)
        if (!RemoteTransferOverview.upsert(this, fingerprint, next)) return false
        reloadJobs(next.optString("id"))
        renderStatus()
        return true
    }
    private fun showQueue() {
        val snapshot = queue.toList()
        if (snapshot.isEmpty()) return
        val labels = snapshot.map {
            val direction = if (it.optString("kind") == "upload") "↑" else "↓"
            val ready = if (it.optBoolean("ready")) " ✓" else ""
            "$direction ${it.optString("name")}$ready"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle(R.string.remote_files_queue)
            .setItems(labels) { _, index ->
                if (!busy) { job = snapshot[index]; renderStatus() }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }
    private fun renderStatus() {
        if (!::statusLabel.isInitialized) return
        val connected = session() != null
        val current = job
        pathLabel.text = path
        if (RemoteTransferOverview.isRunning(fingerprint)) {
            val progress = RemoteTransferOverview.current(fingerprint, current?.optString("id").orEmpty())
            statusLabel.text = if (progress != null) "${progress.bytes} / ${progress.total}" else getString(R.string.remote_files_working)
        } else if (!busy) statusLabel.text = when {
            current?.optString("lastError")?.isNotBlank() == true -> current.optString("lastError")
            current != null -> getString(R.string.remote_files_pending, current.optString("name"))
            connected -> getString(R.string.background_online)
            else -> getString(R.string.remote_files_offline)
        }
        retry.isEnabled = !busy && current != null && (connected || current.optBoolean("ready"))
        discard.isEnabled = !busy && current != null
        cancel.isEnabled = RemoteTransferOverview.isRunning(fingerprint)
        queueButton.text = "${getString(R.string.remote_files_queue)} (${queue.size})"
        queueButton.isEnabled = !busy && queue.isNotEmpty()
        upload.isEnabled = !busy && queue.size < MAX_JOBS && connected
    }
    private fun navigate(destination: String) {
        if (destination == "/sdcard" || destination.startsWith("/sdcard/") ||
            destination.startsWith("/storage/emulated/0")) {
            path = destination; refresh()
        }
    }
    private fun refresh() {
        if (busy) return
        val channel = session() ?: run { renderStatus(); return }
        val requestedPath = path
        runJob({ channel.list(requestedPath) }) { result ->
            entries = result
            val pal = OpalCastTheme.resolve(this)
            list.adapter = object : BaseAdapter() {
                override fun getCount() = result.size
                override fun getItem(position: Int) = result[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                    val entry = result[position]
                    val card = (convertView as? LinearLayout) ?: LinearLayout(this@RemoteFilesActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        background = OpalCastTheme.homeSurface(this@RemoteFilesActivity, pal, interactive = true)
                        setPadding(dp(16), dp(14), dp(16), dp(14))
                    }
                    card.removeAllViews()
                    card.addView(OpalCastTheme.buildBadge(
                        this@RemoteFilesActivity,
                        if (entry.directory) "DIR" else "FILE",
                        if (entry.directory) pal.accentSoft else pal.chipBg,
                        if (entry.directory) pal.accent else pal.inkSecondary,
                        if (entry.directory) pal.accentBorder else pal.border,
                    ), LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(12) })
                    card.addView(TextView(this@RemoteFilesActivity).apply {
                        text = entry.name
                        setTextColor(pal.inkPrimary)
                        textSize = 14.5f
                        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    return card
                }
            }
        }
    }
    private fun mutate(operation: (RemoteFileSession) -> Unit) {
        val channel = session() ?: return
        runJob({ operation(channel) }) { refresh() }
    }
    private fun promptName(entry: RemoteFileSession.Entry?) {
        val input = EditText(this).apply { setText(entry?.name.orEmpty()); isSingleLine = true }
        AlertDialog.Builder(this).setTitle(if (entry == null) R.string.remote_files_folder else R.string.remote_files_rename)
            .setView(input).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty() && !name.startsWith(".") && '/' !in name && '\\' !in name) {
                    val parent = entry?.path?.substringBeforeLast('/') ?: path
                    val target = "$parent/$name"
                    mutate { if (entry == null) it.mkdir(target) else it.rename(entry.path, target) }
                }
            }.show()
    }
    private fun resumeJob() {
        val current = job ?: return
        if (current.optString("kind") == "download" && current.optBoolean("ready")) {
            chooseDestination(current); return
        }
        val channel = if (current.has("offerId")) {
            if (current.optString("offerEpoch") != BackgroundDevicePool.processEpoch) null else
                BackgroundDevicePool.incomingShareSession(current.optLong("offerRoute"), current.optString("offerId"))
        } else session()
        if (channel == null) { renderStatus(); statusLabel.text = getString(R.string.remote_files_offline); return }
        if (!RemoteTransferOverview.startTransfer(this, fingerprint, current, channel))
            statusLabel.text = getString(R.string.remote_files_transfer_busy)
    }
    private fun chooseDestination(current: JSONObject) {
        saveJobId = current.optString("id")
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"; putExtra(Intent.EXTRA_TITLE, current.optString("name"))
        }, PICK_SAVE)
    }
    @Deprecated("Android document picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || busy) {
            if (requestCode == PICK_SAVE) saveJobId = null
            return
        }
        val uri = data?.data ?: return
        if (requestCode == PICK_UPLOAD && queue.size < MAX_JOBS) {
            val startNow = queue.isEmpty()
            val metadata = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) to (if(it.isNull(1)) 0L else it.getLong(1)) else null
            } ?: return
            val name = metadata.first.takeIf { it.isNotBlank() && '/' !in it && '\\' !in it && !it.startsWith(".") } ?: return
            if (runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isFailure) {
                acceptLocalClip(android.content.ClipData.newRawUri(name, uri), null, uploadDirectory)
                return
            }
            persist(JSONObject().put("kind", "upload").put("path", "$uploadDirectory/$name")
                .put("name", name).put("size",metadata.second.coerceAtLeast(0)).put("uri", uri.toString()).put("token", RemoteFileSession.newToken()))
            if (startNow) resumeJob()
        } else if (requestCode == PICK_SAVE) {
            val current = queue.firstOrNull { it.optString("id") == saveJobId } ?: return
            saveJobId = null
            job = current
            if (current.optString("kind") != "download" || !current.optBoolean("ready")) return
            if (!RemoteTransferOverview.export(this, fingerprint, current, uri))
                statusLabel.text = getString(R.string.remote_files_transfer_busy)
        }
    }
    private fun discardJob() {
        val current = job ?: return
        RemoteTransferOverview.discard(this, fingerprint, current)
        reloadJobs()
        renderStatus()
    }
    private class LeasedJob(private val lease: Closeable?, private val block: (() -> Unit) -> Unit) : Runnable {
        private val released = java.util.concurrent.atomic.AtomicBoolean(false)
        private fun release() { if (released.compareAndSet(false, true)) lease?.close() }
        override fun run() { try { block(::release) } finally { release() } }
        fun cancelPending() { release() }
    }
    private fun <T> runJob(operation: () -> T, success: (T) -> Unit) {
        if (busy || isDestroyed) return
        busy = true
        renderStatus()
        statusLabel.text = getString(R.string.remote_files_working)
        try {
            worker.execute {
                val result = runCatching(operation)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    busy = false; renderStatus()
                    result.onSuccess(success).onFailure {
                        statusLabel.text = it.message ?: getString(R.string.remote_files_failed)
                    }
                }
            }
        } catch (e: RuntimeException) {
            busy = false; renderStatus()
            statusLabel.text = e.message ?: getString(R.string.remote_files_failed)
        }
    }
    override fun onResume() {
        super.onResume()
        visible = true
        if (::fingerprint.isInitialized) { reloadJobs(); renderStatus() }
    }
    override fun onPause() {
        visible = false
        super.onPause()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("path", path)
        outState.putString("uploadDirectory", uploadDirectory)
        outState.putString("saveJobId", saveJobId)
        outState.putString("selectedJobId", job?.optString("id"))
        super.onSaveInstanceState(outState)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra("fingerprint") != fingerprint) return
        setIntent(intent)
        if (handleShareIntent(intent)) return
        if (busy) return
        val id=intent.getStringExtra("jobId") ?: return
        queue.firstOrNull { it.optString("id")==id }?.let { job=it;renderStatus() }
    }
    override fun onDestroy() {
        BackgroundDevicePool.removeListener(connectionListener)
        RemoteTransferOverview.removeListener(transferListener)
        val pending=worker.shutdownNow().filterIsInstance<LeasedJob>()
        pending.forEach { it.cancelPending() }
        super.onDestroy()
    }
    companion object {
        private val STAGING_LOCK = Any()
        private const val MAX_JOBS = 16
        private const val PICK_UPLOAD = 7101
        private const val PICK_SAVE = 7102
    }
}
