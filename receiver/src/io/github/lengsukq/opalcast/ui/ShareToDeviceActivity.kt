package io.github.lengsukq.opalcast.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import io.github.lengsukq.opalcast.R
import io.github.lengsukq.opalcast.net.BackgroundDevicePool
import io.github.lengsukq.opalcast.net.SharedContentPolicy

/** Android share sheet: explicit device selection; never trust a destination from the intent. */
class ShareToDeviceActivity : Activity() {
    private var dialog: AlertDialog? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) { finish(); return }
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) { finish(); return }
        val uris = runCatching {
            val result = linkedSetOf<Uri>()
            if (action == Intent.ACTION_SEND_MULTIPLE) {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.addAll(it) }
            } else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.add(it) }
            intent.clipData?.let { clip ->
                require(clip.itemCount <= SharedContentPolicy.MAX_ITEMS)
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { result.add(it) }
            }
            require(result.size <= SharedContentPolicy.MAX_ITEMS && result.all { it.scheme == "content" })
            result.toList()
        }.getOrElse { fail(R.string.share_invalid); return }
        val text = if (uris.isEmpty()) runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty() }.getOrDefault("") else ""
        if (uris.isEmpty() && !SharedContentPolicy.validText(text)) { fail(R.string.share_invalid); return }
        val targets = BackgroundDevicePool.shareTargets()
        if (targets.isEmpty()) { fail(R.string.remote_files_offline); return }
        dialog = AlertDialog.Builder(this)
            .setTitle(if (uris.isEmpty()) R.string.share_clipboard_to_device else R.string.share_to_device)
            .setItems(targets.map { "${it.file.name} · ${it.file.fingerprint.takeLast(8)}" }.toTypedArray()) { _, index ->
                val target = targets[index]
                if (uris.isEmpty()) {
                    val url = SharedContentPolicy.webLink(text.trim())
                    if (url != null) {
                        dialog = AlertDialog.Builder(this).setTitle(target.file.name).setMessage(url)
                            .setPositiveButton(R.string.share_open_link) { _, _ -> sendText(target.route, url, true) }
                            .setNegativeButton(R.string.share_clipboard_to_device) { _, _ -> sendText(target.route, text, false) }
                            .setNeutralButton(android.R.string.cancel) { _, _ -> finish() }.setOnCancelListener { finish() }.show()
                    } else sendText(target.route, text, false)
                } else confirm(target, uris)
            }.setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }.show()
    }
    private fun sendText(route: Long, text: String, open: Boolean) {
        if (if (open) BackgroundDevicePool.openLink(route, text) else BackgroundDevicePool.sendClipboard(route, text)) {
                        Toast.makeText(this, R.string.share_sent, Toast.LENGTH_SHORT).show(); finish()
                    } else fail(R.string.remote_files_offline)
    }

    private fun confirm(target: BackgroundDevicePool.ShareTarget, uris: List<Uri>) {
        dialog = AlertDialog.Builder(this).setTitle(target.file.name)
            .setMessage(getString(R.string.share_confirm_files, uris.size))
            .setPositiveButton(android.R.string.ok) { _, _ -> send(target, uris) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }.show()
    }

    private fun send(target: BackgroundDevicePool.ShareTarget, uris: List<Uri>) {
        val file = target.file
        if (BackgroundDevicePool.shareTargets().none { it.route == target.route && it.file.fingerprint == file.fingerprint }) {
            fail(R.string.remote_files_offline); return
        }
        val clip = android.content.ClipData.newRawUri("OpalCast files", uris.first())
        uris.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it)) }
        try {
            startActivity(Intent(this, RemoteFilesActivity::class.java).apply {
                putExtra("host", file.host); putExtra("port", file.port)
                putExtra("fingerprint", file.fingerprint); putExtra("name", file.name)
                putExtra("shareDirectory", "/sdcard/Download")
                data = Uri.parse("opalcast-files://device/${file.fingerprint}")
                clipData = clip
                addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            finish()
        } catch (_: RuntimeException) { fail(R.string.remote_files_failed) }
    }

    private fun fail(message: Int) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); finish() }
    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }
}
