package io.github.lengsukq.opalcast.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import io.github.lengsukq.opalcast.R
import io.github.lengsukq.opalcast.net.BackgroundDevicePool

/** Explicit accept/save; an invitation is bound to the original authenticated session. */
class ReceiveHostShareActivity : Activity() {
    private var dialog: AlertDialog? = null
    private var share: BackgroundDevicePool.IncomingShare? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null || intent.getStringExtra("epoch") != BackgroundDevicePool.processEpoch) { finish(); return }
        val route = intent.getLongExtra("route", -1)
        val id = intent.getStringExtra("id").orEmpty()
        val offer = BackgroundDevicePool.incomingShare(route, id) ?: run { fail(); return }
        share = offer
        val url = offer.invitation.url
        if (url != null) {
            dialog = AlertDialog.Builder(this).setTitle(offer.device).setMessage(url)
                .setPositiveButton(R.string.share_open_link) { _, _ ->
                    if (BackgroundDevicePool.incomingShare(route, id) == null) { fail(); return@setPositiveButton }
                    val opened = runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }.isSuccess
                    if (opened) { BackgroundDevicePool.finishIncomingShare(route, id, true); finish() } else fail()
                }.setNegativeButton(R.string.incoming_share_reject) { _, _ -> reject(); finish() }
                .setNeutralButton(android.R.string.cancel) { _, _ -> finish() }.setOnCancelListener { finish() }.show()
            return
        }
        dialog = AlertDialog.Builder(this).setTitle(offer.device)
            .setMessage(getString(R.string.incoming_share_confirm, offer.invitation.name,
                android.text.format.Formatter.formatFileSize(this, offer.invitation.size)))
            .setPositiveButton(R.string.incoming_share_accept) { _, _ -> download(offer) }
            .setNegativeButton(R.string.incoming_share_reject) { _, _ -> reject(); finish() }
            .setNeutralButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }.show()
    }

    private fun download(offer: BackgroundDevicePool.IncomingShare) {
        val target = BackgroundDevicePool.fileTarget(offer.fingerprint) ?: run { fail(); return }
        if (BackgroundDevicePool.incomingShare(offer.route, offer.invitation.id) == null) { fail(); return }
        try {
            startActivity(Intent(this, RemoteFilesActivity::class.java).apply {
                putExtra("host", target.host); putExtra("port", target.port)
                putExtra("fingerprint", target.fingerprint); putExtra("name", offer.device)
                putExtra("offerEpoch", BackgroundDevicePool.processEpoch); putExtra("offerRoute", offer.route)
                putExtra("offerId", offer.invitation.id)
                data = android.net.Uri.parse("opalcast-files://device/${target.fingerprint}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
            })
            finish()
        } catch (_: RuntimeException) { fail() }
    }
    private fun reject() { share?.let { BackgroundDevicePool.finishIncomingShare(it.route, it.invitation.id, false) } }
    private fun fail() { Toast.makeText(this, R.string.remote_files_failed, Toast.LENGTH_LONG).show(); finish() }
    override fun onDestroy() { dialog?.dismiss(); super.onDestroy() }
}
