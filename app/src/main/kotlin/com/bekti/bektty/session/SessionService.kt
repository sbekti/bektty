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
import android.os.PowerManager
import com.bekti.bektty.BekttyApplication
import com.bekti.bektty.MainActivity
import com.bekti.bektty.R
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps BekTTY running while any host is connected, so sessions survive leaving the app.
 * Its notification names the hosts and offers Disconnect all. It holds a wake lock while the user
 * chose to keep the device running with the screen off.
 */
class SessionService : Service() {
    private val scope = MainScope()
    private val sessions get() = (application as BekttyApplication).sessions
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
    }

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val first = notification(sessions.workspaces.value.map { it.host.displayName })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, first)
        }
        scope.launch {
            sessions.keepAwake.collect { on ->
                if (on && !wakeLock.isHeld) {
                    wakeLock.acquire()
                } else if (!on && wakeLock.isHeld) {
                    wakeLock.release()
                }
            }
        }
        scope.launch {
            sessions.workspaces.collect { open ->
                if (open.isEmpty()) {
                    stopSelf()
                } else {
                    manager.notify(NOTIFICATION_ID, notification(open.map { it.host.displayName }))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT_ALL) sessions.disconnectAll()
        return START_NOT_STICKY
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
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private companion object {
        const val CHANNEL = "connections"
        const val NOTIFICATION_ID = 1
        const val ACTION_DISCONNECT_ALL = "com.bekti.bektty.DISCONNECT_ALL"
        const val WAKE_LOCK_TAG = "bektty:connected"
    }
}
