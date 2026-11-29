package com.targettriangle.airplaytv

import android.app.Activity
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Full-screen receiver. While this activity is in the foreground the TV is advertised as an
 * AirPlay target; mirrored video goes to the SurfaceView, audio to the AudioTrack.
 */
class MainActivity : Activity(), SurfaceHolder.Callback, ReceiverListener {
    private lateinit var surfaceView: SurfaceView
    private lateinit var idle: View
    private lateinit var status: TextView
    private lateinit var title: TextView
    private lateinit var identity: DeviceIdentity

    private var video: VideoDecoder? = null
    private var audio: AudioPlayer? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var running = false
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    @Volatile private var clientName: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        surfaceView = findViewById(R.id.surface)
        idle = findViewById(R.id.idle)
        status = findViewById(R.id.status)
        title = findViewById(R.id.title)
        identity = DeviceIdentity(this)
        surfaceView.holder.addCallback(this)
        hideSystemUi()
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

    // ---- surface lifecycle drives the receiver -------------------------------------------

    override fun surfaceCreated(holder: SurfaceHolder) {
        startReceiver(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopReceiver()
    }

    private fun startReceiver(holder: SurfaceHolder) {
        if (running) return
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("airplay-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        video = VideoDecoder(holder.surface, ::onDecodedSize) { runOnUiThread { showIdle(false) } }
        audio = AudioPlayer()
        val (w, h) = displaySize()
        val port = NativeReceiver.start(
            name = identity.name,
            deviceId = identity.deviceId,
            hwAddr = identity.hwAddr,
            keyFile = identity.keyFile,
            width = w, height = h, fps = 60,
            h265 = false,
            listener = this,
        )
        running = port > 0
        Log.i(TAG, "receiver start -> $port")
        title.text = identity.name
        status.text = if (running) {
            getString(R.string.ready, identity.name, localAddress() ?: "?")
        } else {
            getString(R.string.failed, port)
        }
        showIdle(true)
    }

    private fun stopReceiver() {
        if (running) NativeReceiver.stop()
        running = false
        video?.release(); video = null
        audio?.release(); audio = null
        multicastLock?.release(); multicastLock = null
    }

    override fun onDestroy() {
        stopReceiver()
        super.onDestroy()
    }

    private fun displaySize(): Pair<Int, Int> {
        // Ask senders for at most 1080p: the stream is decoded in hardware and scaled up anyway.
        val dm = resources.displayMetrics
        val w = maxOf(dm.widthPixels, dm.heightPixels)
        val h = minOf(dm.widthPixels, dm.heightPixels)
        return if (w > 1920) 1920 to 1080 else w to h
    }

    private fun localAddress(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address }?.hostAddress
    } catch (e: Exception) { null }

    // ---- UI ------------------------------------------------------------------------------

    private fun showIdle(show: Boolean) {
        idle.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun onDecodedSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        videoW = w; videoH = h
        runOnUiThread { fitSurface() }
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

    // ---- native callbacks (native threads) -----------------------------------------------

    override fun onConnections(count: Int) {
        Log.i(TAG, "connections: $count")
        if (count == 0) runOnUiThread {
            status.text = getString(R.string.ready, identity.name, localAddress() ?: "?")
            showIdle(true)
        }
    }

    override fun onClient(name: String, model: String, deviceId: String) {
        Log.i(TAG, "client $name ($model) $deviceId")
        clientName = name
        runOnUiThread { status.text = getString(R.string.connecting, name) }
    }

    override fun onVideoFormat(h265: Boolean, width: Int, height: Int) {
        video?.setFormat(h265, width, height)
    }

    override fun onVideoFrame(data: ByteArray, ptsUs: Long) {
        video?.submit(data, ptsUs)
    }

    override fun onVideoReset() {
        video?.reset()
        runOnUiThread {
            status.text = getString(R.string.ready, identity.name, localAddress() ?: "?")
            showIdle(true)
        }
    }

    override fun onVideoFlush() {
        video?.reset()
    }

    override fun onAudioFormat(ct: Int, samplesPerFrame: Int) {
        audio?.setFormat(ct)
        if (ct == 2) runOnUiThread {
            // Audio-only AirPlay (music): keep the idle screen but say who is playing.
            status.text = getString(R.string.playing_audio, clientName ?: "AirPlay")
        }
    }

    override fun onAudioCompressed(data: ByteArray, ptsUs: Long) {
        audio?.submitCompressed(data)
    }

    override fun onAudioPcm(data: ByteArray, ptsUs: Long) {
        audio?.submitPcm(data)
    }

    override fun onAudioFlush() {
        audio?.flush()
    }

    override fun onVolume(gain: Float) {
        audio?.setVolume(gain)
    }

    companion object {
        private const val TAG = "AirPlayTV"
    }
}
