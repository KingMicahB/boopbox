package com.cardplayer.device

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.cardplayer.BoopBoxApp
import com.cardplayer.MainActivity
import com.cardplayer.R

/**
 * Keeps the app alive in the background while a speaker box is paired, so the box can ask this phone for a card
 * it has not got even when BoopBox is not on screen. Android asks for a notification in return.
 */
class BoxService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = BoopBoxApp.get(this).box
        val box = manager.paired.value
        if (box == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.box_channel), NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) }
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_boopbox)
            .setContentTitle(getString(R.string.box_notification, box.name))
            .setContentIntent(open)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION, notification,
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            )
        } catch (e: Exception) {
            // Android refuses this without the Bluetooth permission, or when started from the background.
            Log.w(TAG, "can't stay in the background", e)
            stopSelf()
            return START_NOT_STICKY
        }
        manager.start()
        return START_STICKY
    }

    companion object {
        private const val TAG = "BoxService"
        private const val CHANNEL = "box"
        private const val NOTIFICATION = 7301

        fun start(context: Context) {
            if (!BoxLink.hasPermission(context)) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, BoxService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "can't start", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BoxService::class.java))
        }
    }
}
