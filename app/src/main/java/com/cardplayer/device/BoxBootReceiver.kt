package com.cardplayer.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.cardplayer.BoopBoxApp

/**
 * Brings the link to a paired speaker box back after the phone restarts or the app is updated: without it the box
 * would find no phone to ask for a card until somebody opened BoopBox.
 */
class BoxBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val manager = BoopBoxApp.get(context).box
        if (manager.paired.value == null) return
        manager.start()
        BoxService.start(context)
    }
}
