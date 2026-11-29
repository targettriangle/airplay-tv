package com.targettriangle.airplaytv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Starts the receiver service when the TV boots (or the app is updated). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i("AirPlayBoot", "starting receiver on ${intent.action}")
        ReceiverService.start(context)
    }
}
