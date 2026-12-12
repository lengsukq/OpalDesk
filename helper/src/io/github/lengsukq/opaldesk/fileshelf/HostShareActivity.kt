package io.github.lengsukq.opaldesk.fileshelf

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.HostShareTarget
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.hostShareTargets
import io.github.lengsukq.opaldesk.offerHostFile
import io.github.lengsukq.opaldesk.offerHostLink
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException

/** A share target only stages user-selected content; the receiver must explicitly accept it. */
class HostShareActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var task: Job? = null
    private var dialog: AlertDialog? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) { finish(); return }
        if (intent.action !in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) { finish(); return }
        val uris = runCatching {
            val result = linkedSetOf<Uri>()
            if (intent.action == Intent.ACTION_SEND_MULTIPLE)
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.addAll(it) }
            else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.add(it) }
            intent.clipData?.let { clip ->
                require(clip.itemCount <= MAX_ITEMS)
                repeat(clip.itemCount) { clip.getItemAt(it).uri?.let(result::add) }
            }
            require(result.size <= MAX_ITEMS && result.all { it.scheme == "content" })
            result.toList()
        }.getOrElse { fail(R.string.host_share_invalid); return }
        val link = if (uris.isEmpty()) runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim() }.getOrNull() else null
        if (uris.isEmpty() && (link == null || link.length > 2048 || !link.startsWith("https://", true) && !link.startsWith("http://", true))) {
            fail(R.string.host_share_invalid); return
        }
        scope.launch {
            val targets = withContext(Dispatchers.IO) { BridgeClient.hostShareTargets() }
            if (isFinishing || isDestroyed) return@launch
            if (targets.isEmpty()) { fail(R.string.host_share_no_device); return@launch }
            dialog = AlertDialog.Builder(this@HostShareActivity).setTitle(R.string.host_share_title)
                .setItems(targets.map { "${it.name} · ${it.id.takeLast(8)}" }.toTypedArray()) { _, index ->
                    if (link == null) confirm(targets[index], uris) else confirmLink(targets[index], link)
                }.setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                .setOnCancelListener { finish() }.show()
        }
    }

    private fun confirmLink(target: HostShareTarget, link: String) {
        dialog = AlertDialog.Builder(this).setTitle(target.name).setMessage(link)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                scope.launch {
                    val sent = withContext(Dispatchers.IO) { BridgeClient.offerHostLink(target, link) }
                    Toast.makeText(this@HostShareActivity, if (sent) getString(R.string.host_share_result, 1, 1)
                        else getString(R.string.host_share_invalid), Toast.LENGTH_LONG).show(); finish()
                }
            }.setNegativeButton(android.R.string.cancel) { _, _ -> finish() }.setOnCancelListener { finish() }.show()
    }

    private fun confirm(target: HostShareTarget, uris: List<Uri>) {
        dialog = AlertDialog.Builder(this).setTitle(target.name)
            .setMessage(getString(R.string.host_share_confirm, uris.size))
            .setPositiveButton(android.R.string.ok) { _, _ -> stage(target, uris) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }.show()
    }

    @Suppress("DEPRECATION")
    private fun stage(target: HostShareTarget, uris: List<Uri>) {
        if (task?.isActive == true) return
        val progress = ProgressDialog(this).apply {
            setTitle(R.string.host_share_title)
            setMessage(getString(R.string.host_share_preparing, 1, uris.size))
            setCancelable(true); setCanceledOnTouchOutside(false)
            setOnCancelListener { task?.cancel(); finish() }; show()
        }
        dialog = progress
        task = scope.launch {
            var offered = 0
            try {
                for ((index, uri) in uris.withIndex()) {
                    progress.setMessage(getString(R.string.host_share_preparing, index + 1, uris.size))
                    val ok = withContext(Dispatchers.IO) {
                        var temp: File? = null
                        try {
                            val raw = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                            val name = FileShelfPolicy.safeName(raw).map { if (it in ":*?\"<>|") '_' else it }.joinToString("")
                            val staged = File.createTempFile("opal-host-share-", ".tmp", cacheDir).also { temp = it }
                            contentResolver.openInputStream(uri)?.use { input ->
                                staged.outputStream().use { output ->
                                    val buffer = ByteArray(256 * 1024); var total = 0L
                                    while (true) {
                                        ensureActive()
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        if (count == 0) continue
                                        total += count
                                        if (total > MAX_FILE) throw IOException("File too large")
                                        output.write(buffer, 0, count)
                                    }
                                }
                            } ?: throw IOException("Source unavailable")
                            ensureActive()
                            BridgeClient.offerHostFile(target, name, staged)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { false }
                        finally { temp?.delete() }
                    }
                    if (ok) offered++ else break
                }
                Toast.makeText(this@HostShareActivity, getString(R.string.host_share_result, offered, uris.size), Toast.LENGTH_LONG).show()
                finish()
            } finally { progress.dismiss() }
        }
    }

    private fun fail(message: Int) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); finish() }
    override fun onDestroy() { scope.cancel(); dialog?.dismiss(); super.onDestroy() }
    companion object { private const val MAX_ITEMS = 8; private const val MAX_FILE = 512L * 1024 * 1024 }
}
