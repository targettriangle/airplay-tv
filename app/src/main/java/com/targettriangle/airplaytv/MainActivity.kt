package com.targettriangle.airplaytv

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * The screen. Opened by hand it shows the receiver's status; opened by [ReceiverService] when
 * mirroring starts it shows the stream, and closes itself again when mirroring stops.
 */
class MainActivity : Activity(), SurfaceHolder.Callback, ReceiverUi {
    private lateinit var surfaceView: SurfaceView
    private lateinit var idle: View
    private lateinit var status: TextView
    private lateinit var title: TextView

    private var forStream = false
    private var sawMirroring = false
    private var surfaceReady = false
    private var videoW = 0
    private var videoH = 0
    private var attached: ReceiverService? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        surfaceView = findViewById(R.id.surface)
        idle = findViewById(R.id.idle)
        status = findViewById(R.id.status)
        title = findViewById(R.id.title)
        surfaceView.holder.addCallback(this)
        forStream = intent.getBooleanExtra(EXTRA_FOR_STREAM, false)
        if (forStream) wakeForStream()
        ReceiverService.start(this)
        hideSystemUi()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_FOR_STREAM, false)) {
            forStream = true
            wakeForStream()
        }
    }

    /** Show above the screensaver/lock screen and wake the TV for an incoming stream. */
    private fun wakeForStream() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        ScreenWaker.wake(this)
    }

    override fun onStart() {
        super.onStart()
        attach()
    }

    override fun onStop() {
        attached?.detachUi(this)
        attached = null
        super.onStop()
    }

    /** The service may still be starting when the screen opens; retry until it is there. */
    private fun attach() {
        val s = ReceiverService.instance
        if (s == null) {
            surfaceView.postDelayed({ if (!isFinishing && attached == null) attach() }, 100)
            return
        }
        attached = s
        s.attachUi(this)
        if (surfaceReady) s.attachSurface(surfaceView.holder.surface)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
    }

    // ---- surface -------------------------------------------------------------------------

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        attached?.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        attached?.detachSurface()
    }

    // ---- ReceiverUi (main thread) --------------------------------------------------------

    override fun onState(state: ReceiverState) {
        title.text = state.name
        status.text = when {
            !state.running -> getString(R.string.failed, state.error)
            state.mirroring -> getString(R.string.connecting, state.client ?: "AirPlay")
            state.playingAudio -> getString(R.string.playing_audio, state.client ?: "AirPlay")
            state.client != null -> getString(R.string.connecting, state.client)
            else -> getString(R.string.ready, state.name, localAddress() ?: "?") + overlayHint()
        }
        if (state.mirroring) {
            sawMirroring = true
        } else {
            showIdle(true)
            // Opened for a stream that has now ended: go back to whatever was on before.
            if (forStream && sawMirroring) finish()
        }
    }

    override fun onVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        videoW = width; videoH = height
        fitSurface()
    }

    override fun onFirstFrame() {
        showIdle(false)
    }

    private fun overlayHint(): String =
        if (Build.VERSION.SDK_INT >= 29 && !Settings.canDrawOverlays(this)) "\n\n" + getString(R.string.overlay_hint) else ""

    private fun showIdle(show: Boolean) {
        idle.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** Letterbox the SurfaceView to the stream's aspect ratio. */
    private fun fitSurface() {
        val parent = surfaceView.parent as View
        val pw = parent.width.takeIf { it > 0 } ?: return
        val ph = parent.height.takeIf { it > 0 } ?: return
        if (videoW == 0 || videoH == 0) return
        val scale = minOf(pw.toFloat() / videoW, ph.toFloat() / videoH)
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        lp.width = (videoW * scale).toInt()
        lp.height = (videoH * scale).toInt()
        surfaceView.layoutParams = lp
    }

    private fun localAddress(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address }?.hostAddress
    } catch (e: Exception) { null }

    companion object {
        const val EXTRA_FOR_STREAM = "for_stream"
    }
}
