package com.bekti.bektty.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.bekti.bektty.BekttyApplication
import com.bekti.bektty.MainActivity
import com.bekti.bektty.R
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps BekTTY running while any host is connected, so sessions survive leaving the app.
 * Its notification names the hosts and offers Disconnect all.
 */
class SessionService : Service() {
    private val scope = MainScope()
    private val sessions get() = (application as BekttyApplication).sessions
    private val manager get() = getSystemService(NotificationManager::class.java)
    private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT_ALL) sessions.disconnectAll() else startForeground()
        if (lastStartId == 0) watchWorkspaces()
        lastStartId = startId
        return START_NOT_STICKY
    }

    /**
     * Keeps the notification up to date, and stops once no host is open. It starts after the first start
     * command is answered, because stopping before that ends the app. Stopping with the last start's ID
     * leaves the service running when a newer start is on its way.
     */
    private fun watchWorkspaces() {
        scope.launch {
            sessions.workspaces.collect { open ->
                if (open.isEmpty()) {
                    stopSelf(lastStartId)
                } else {
                    manager.notify(NOTIFICATION_ID, notification(open.map { it.host.displayName }))
                }
            }
        }
    }

    /**
     * Answers each startForegroundService(), also when the service already runs: Android takes a restricted
     * app's service out of the foreground when the device locks, and ends the app if it isn't answered.
     */
    private fun startForeground() {
        val current = notification(sessions.workspaces.value.map { it.host.displayName })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, current, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, current)
        }
    }

    private fun notification(hosts: List<String>): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val disconnect = PendingIntent.getService(
            this,
            0,
            Intent(this, SessionService::class.java).setAction(ACTION_DISCONNECT_ALL),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                if (hosts.size == 1) {
                    getString(R.string.notification_one, hosts.first())
                } else {
                    resources.getQuantityString(R.plurals.notification_many, hosts.size, hosts.size)
                }
            )
            .setContentText(hosts.takeIf { it.size > 1 }?.joinToString(", "))
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(null, getString(R.string.disconnect_all), disconnect).build()
            )
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private companion object {
        const val CHANNEL = "connections"
        const val NOTIFICATION_ID = 1
        const val ACTION_DISCONNECT_ALL = "com.bekti.bektty.DISCONNECT_ALL"
    }
}
