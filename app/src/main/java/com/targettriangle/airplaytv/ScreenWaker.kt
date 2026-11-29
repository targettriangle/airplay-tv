package com.targettriangle.airplaytv

import android.content.Context
import android.os.PowerManager
import android.util.Log

/**
 * Wakes the TV out of its screensaver (Ambient mode / Backdrop) or screen-off standby.
 * A screensaver is drawn above every activity, so opening the mirroring screen alone is not
 * enough. A wake lock that causes a wake-up moves the device from "dreaming" to "awake",
 * which ends the screensaver.
 */
object ScreenWaker {
    @Suppress("DEPRECATION")
    fun wake(context: Context) {
        val pm = context.getSystemService(PowerManager::class.java)
        val lock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "airplaytv:mirroring",
        )
        lock.acquire(5_000L)
        Log.i("ScreenWaker", "wake requested (interactive=${pm.isInteractive})")
    }
}
