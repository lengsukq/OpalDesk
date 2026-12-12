package io.github.lengsukq.opalcast.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.lengsukq.opalcast.R
import io.github.lengsukq.opalcast.ui.ReceiveHostShareActivity

/** Notification carries no URL or private file content; the activity revalidates the live invitation. */
internal object IncomingShareNotifications {
    private const val CHANNEL = "opalcast_incoming_shares"
    private val tags = linkedMapOf<Long, MutableSet<String>>()
    fun show(context: Context, epoch: String, route: Long, device: String, offer: HostFileInvitation) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val tag = "opal-share:$epoch:$route:${offer.id}"
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL,
                context.getString(R.string.incoming_shares), NotificationManager.IMPORTANCE_DEFAULT))
            if (Build.VERSION.SDK_INT >= 24 && !nm.areNotificationsEnabled()) return
            val intent = Intent(context, ReceiveHostShareActivity::class.java).apply {
                putExtra("epoch", epoch); putExtra("route", route); putExtra("id", offer.id)
                data = android.net.Uri.parse("opalcast-share://$epoch/$route/${offer.id}")
            }
            val pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            @Suppress("DEPRECATION") val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
            nm.notify(tag, 1, builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(context.getString(R.string.incoming_shares)).setContentText(device.take(100))
                .setContentIntent(pending).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE).build())
            tags.getOrPut(route) { linkedSetOf() }.add(tag)
        }
    }
    fun cancel(context: Context, route: Long, id: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val set = tags[route] ?: return
        set.filter { it.endsWith(":$id") }.forEach { nm.cancel(it, 1); set.remove(it) }
        if (set.isEmpty()) tags.remove(route)
    }
    fun cancelRoute(context: Context, route: Long) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        tags.remove(route)?.forEach { nm.cancel(it, 1) }
    }
}
