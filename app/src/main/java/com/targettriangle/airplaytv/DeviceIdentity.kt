package com.targettriangle.airplaytv

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.security.SecureRandom

/** Stable receiver identity: a random, locally administered MAC-style id and a display name. */
class DeviceIdentity(private val context: Context) {
    private val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)

    val hwAddr: ByteArray by lazy {
        prefs.getString("hw", null)?.let { hex -> hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
            ?: ByteArray(6).also {
                SecureRandom().nextBytes(it)
                it[0] = ((it[0].toInt() and 0xFC) or 0x02).toByte() // unicast, locally administered
                prefs.edit().putString("hw", it.joinToString("") { b -> "%02x".format(b) }).apply()
            }
    }

    val deviceId: String get() = hwAddr.joinToString(":") { "%02x".format(it) }

    val name: String
        get() = prefs.getString("name", null)
            ?: Settings.Global.getString(context.contentResolver, "device_name")?.takeIf { it.isNotBlank() }
            ?: Build.MODEL

    val keyFile: String get() = context.filesDir.resolve("airplay.pem").absolutePath
}
