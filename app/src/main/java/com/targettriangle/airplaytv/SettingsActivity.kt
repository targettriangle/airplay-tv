package com.targettriangle.airplaytv

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Receiver settings as a D-pad friendly list of buttons. Every change re-advertises. */
class SettingsActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = (32 * resources.displayMetrics.density).toInt()
            setPadding(pad * 3, pad, pad * 3, pad)
            setBackgroundColor(0xFF101418.toInt())
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0xFF101418.toInt())
            addView(list)
        })
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun onOff(b: Boolean) = getString(if (b) R.string.on else R.string.off)

    private fun render() {
        val focused = list.findFocus()?.id
        list.removeAllViews()
        list.addView(TextView(this).apply {
            text = getString(R.string.settings_title)
            textSize = 28f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 0, 0, 24)
        })
        val name = DeviceIdentity(this).name
        item(1, getString(R.string.setting_name, name)) { rename(name) }
        item(2, getString(R.string.setting_pin, onOff(settings.requirePin))) {
            settings.requirePin = !settings.requirePin; changed()
        }
        item(3, getString(R.string.setting_resolution, if (settings.resolution <= 720) "720p" else "1080p")) {
            settings.resolution = if (settings.resolution <= 720) 1080 else 720; changed()
        }
        item(4, getString(R.string.setting_h265, onOff(settings.h265))) {
            settings.h265 = !settings.h265; changed()
        }
        item(5, getString(R.string.setting_casting, onOff(settings.videoCasting))) {
            settings.videoCasting = !settings.videoCasting; changed()
        }
        item(7, getString(R.string.setting_avsync, syncLabel(settings.avSyncMs))) { chooseSync() }
        item(6, getString(R.string.setting_overlay, onOff(MainActivity.canAutoOpen(this)))) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, getString(R.string.overlay_unavailable, packageName), Toast.LENGTH_LONG).show()
            }
        }
        list.addView(TextView(this).apply {
            text = getString(R.string.privacy) + "\n\nVersion ${BuildConfig.VERSION_NAME}"
            textSize = 14f
            setTextColor(0xFF90A4AE.toInt())
            setPadding(0, 32, 0, 0)
        })
        (focused?.let { list.findViewById<Button>(it) } ?: list.findViewById<Button>(1))?.requestFocus()
    }

    private fun item(id: Int, label: String, onClick: () -> Unit) {
        list.addView(Button(this).apply {
            this.id = id
            text = label
            isAllCaps = false
            textSize = 18f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { onClick() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (8 * resources.displayMetrics.density).toInt()
        })
    }

    private fun syncLabel(ms: Int) = when {
        ms > 0 -> getString(R.string.sync_sound_later, ms)
        ms < 0 -> getString(R.string.sync_picture_later, -ms)
        else -> getString(R.string.sync_none)
    }

    private fun chooseSync() {
        val values = (-300..300 step 25).toList()
        AlertDialog.Builder(this)
            .setTitle(R.string.avsync_title)
            .setSingleChoiceItems(values.map { syncLabel(it) }.toTypedArray(),
                values.indexOf(settings.avSyncMs).coerceAtLeast(0)) { d, i ->
                settings.avSyncMs = values[i]
                AvClock.syncOffsetUs = values[i] * 1000L // live, no restart needed
                d.dismiss()
                render()
            }
            .show()
    }

    private fun rename(current: String) {
        val input = EditText(this).apply {
            setText(current)
            setSingleLine()
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                settings.name = input.text.toString().trim().take(40).ifEmpty { null }
                changed()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun changed() {
        ReceiverService.instance?.restartReceiver()
        render()
    }
}
