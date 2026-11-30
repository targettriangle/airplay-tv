package com.targettriangle.airplaytv

import android.content.Context

/** User settings. Changing any of them restarts the receiver. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Name shown on iPhones and Macs; null = the TV's device name. */
    var name: String?
        get() = prefs.getString("name", null)?.takeIf { it.isNotBlank() }
        set(v) = prefs.edit().putString("name", v).apply()

    /** Require an on-screen PIN the first time a device connects. */
    var requirePin: Boolean
        get() = prefs.getBoolean("pin", false)
        set(v) = prefs.edit().putBoolean("pin", v).apply()

    /** Mirroring resolution asked of senders: 1080 or 720 (lines). */
    var resolution: Int
        get() = prefs.getInt("resolution", 1080)
        set(v) = prefs.edit().putInt("resolution", v).apply()

    /** Offer H.265 to senders (sharper at the same bit rate; needs a hardware HEVC decoder). */
    var h265: Boolean
        get() = prefs.getBoolean("h265", false)
        set(v) = prefs.edit().putBoolean("h265", v).apply()

    /** A/V sync adjustment in ms: positive delays sound, negative delays the picture. */
    var avSyncMs: Int
        get() = prefs.getInt("avsync", 0)
        set(v) = prefs.edit().putInt("avsync", v).apply()

    /** Accept video casting (the AirPlay button in YouTube and other video apps). */
    var videoCasting: Boolean
        get() = prefs.getBoolean("casting", true)
        set(v) = prefs.edit().putBoolean("casting", v).apply()
}
