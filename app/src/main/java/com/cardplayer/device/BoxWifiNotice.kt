package com.cardplayer.device

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.cardplayer.MainActivity
import com.cardplayer.R

/**
 * The notification that says "the box doesn't know the Wi-Fi here": a card is usually tapped on the box with the
 * phone in a pocket, so the question for the Wi-Fi password ([BoxManager.wifiAsk]) has to reach the grown-up
 * outside the app too. Tapping it opens the app, which then asks.
 */
object BoxWifiNotice {
    private const val TAG = "BoxWifiNotice"
    private const val CHANNEL = "box_wifi"
    private const val NOTIFICATION = 7302

    fun show(context: Context) {
        try {
            val notifications = context.getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.box_wifi_channel), NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = PendingIntent.getActivity(
                context, 1,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE
            )
            notifications.notify(
                NOTIFICATION,
                NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.mipmap.ic_boopbox)
                    .setContentTitle(context.getString(R.string.box_wifi_ask_title))
                    .setContentText(context.getString(R.string.box_wifi_notification))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
            )
        } catch (e: Exception) {
            // Notifications not allowed: the app still asks the next time it is opened.
            Log.i(TAG, "can't show the Wi-Fi question as a notification: ${e.message}")
        }
    }

    fun clear(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        } catch (_: Exception) {
        }
    }
}
