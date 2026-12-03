package com.bekti.bektty.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import com.bekti.bektty.MainActivity
import com.bekti.bektty.R
import com.bekti.bektty.data.Host
import com.bekti.bektty.terminal.Alert

/** Notifications for programs that want attention, one per host. Tapping one opens the host. */
internal class AlertNotifier(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.alerts_channel),
                NotificationManager.IMPORTANCE_HIGH
            )
        )
    }

    fun post(host: Host, tab: String?, alert: Alert) {
        // Without the permission the system drops it, so there is nothing to do.
        if (!manager.areNotificationsEnabled()) return
        val name = host.displayName
        val (title, text) = when (alert) {
            is Alert.Notification -> (alert.title ?: name) to
                (alert.body ?: context.getString(R.string.alert_attention))

            Alert.Bell -> name to context.getString(R.string.alert_bell, tab ?: context.getString(R.string.shell))
        }
        val open = PendingIntent.getActivity(
            context,
            host.id.hashCode(),
            MainActivity.openHost(context, host.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSubText(name.takeIf { it != title })
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .build()
        manager.notify(host.id, ID, notification)
    }

    fun clear(host: Host) = manager.cancel(host.id, ID)

    private companion object {
        const val CHANNEL = "alerts"
        const val ID = 1
    }
}
