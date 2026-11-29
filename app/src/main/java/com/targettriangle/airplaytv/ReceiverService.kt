package com.targettriangle.airplaytv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Surface

/** What the screen needs to know. Delivered on the main thread. */
data class ReceiverState(
    val running: Boolean = false,
    val error: Int = 0,
    val name: String = "",
    val client: String? = null,
    val mirroring: Boolean = false,
    val playingAudio: Boolean = false,
)

interface ReceiverUi {
    fun onState(state: ReceiverState)
    fun onVideoSize(width: Int, height: Int)
    fun onFirstFrame()
}

/**
 * Keeps the TV advertised as an AirPlay receiver in the background. Audio plays from here;
 * when a sender starts mirroring, the service opens [MainActivity] and decodes onto its surface.
 */
class ReceiverService : Service(), ReceiverListener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var identity: DeviceIdentity
    private var multicastLock: WifiManager.MulticastLock? = null
    private var audio: AudioPlayer? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile private var state = ReceiverState()
    private var ui: ReceiverUi? = null

    // ---- video: decoder exists only while the screen has a surface ----------------------
    private val videoLock = Object()
    private var video: VideoDecoder? = null
    private var h265 = false
    private var videoW = 0
    private var videoH = 0
    /** Frames since the last key frame, replayed when a surface attaches mid-stream. */
    private val gop = ArrayList<ByteArray>()
    private var gopBytes = 0L

    override fun onCreate() {
        super.onCreate()
        instance = this
        identity = DeviceIdentity(this)
        startForegroundCompat()
        startReceiver()
        watchNetwork()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        networkCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        stopReceiver()
        instance = null
        super.onDestroy()
    }

    // ---- foreground notification ---------------------------------------------------------

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        val notification = builder
            .setSmallIcon(R.drawable.icon)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.service_running))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // ---- receiver lifecycle --------------------------------------------------------------

    private fun startReceiver() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("airplay-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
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
        Log.i(TAG, "receiver start -> $port")
        publish(ReceiverState(running = port > 0, error = if (port > 0) 0 else port, name = identity.name))
    }

    private fun stopReceiver() {
        NativeReceiver.stop()
        detachSurfaceInternal()
        audio?.release(); audio = null
        multicastLock?.release(); multicastLock = null
    }

    /** Re-advertise when the network comes back or changes (new IP, Wi-Fi reconnect). */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        var first = true
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (first) { first = false; return } // already started in onCreate
                main.postDelayed({
                    Log.i(TAG, "network changed: restarting receiver")
                    stopReceiver()
                    startReceiver()
                }, 2000)
            }
        }
        cm.registerDefaultNetworkCallback(cb)
        networkCallback = cb
    }

    private fun displaySize(): Pair<Int, Int> {
        // Ask senders for at most 1080p: decoded in hardware and scaled up anyway.
        val dm = resources.displayMetrics
        val w = maxOf(dm.widthPixels, dm.heightPixels)
        val h = minOf(dm.widthPixels, dm.heightPixels)
        return if (w > 1920) 1920 to 1080 else w to h
    }

    // ---- screen attachment ---------------------------------------------------------------

    fun attachUi(ui: ReceiverUi) {
        this.ui = ui
        ui.onState(state)
    }

    fun detachUi(ui: ReceiverUi) {
        if (this.ui === ui) this.ui = null
    }

    fun attachSurface(surface: Surface) {
        synchronized(videoLock) {
            video?.release()
            val v = VideoDecoder(
                surface,
                refreshRateHz = getSystemService(android.hardware.display.DisplayManager::class.java)
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY).refreshRate,
                onSize = { w, h -> main.post { ui?.onVideoSize(w, h) } },
                onFirstFrame = { main.post { ui?.onFirstFrame() } },
            )
            video = v
            if (videoW > 0) v.setFormat(h265, videoW, videoH)
            // Mirroring started before the screen was up: replay from the last key frame.
            gop.forEach { v.submitBlocking(it) }
        }
    }

    fun detachSurface() = detachSurfaceInternal()

    private fun detachSurfaceInternal() {
        synchronized(videoLock) {
            video?.release()
            video = null
        }
    }

    private fun publish(s: ReceiverState) {
        state = s
        main.post { ui?.onState(s) }
    }

    private fun openScreen() {
        ScreenWaker.wake(this)
        if (Build.VERSION.SDK_INT >= 29 && !Settings.canDrawOverlays(this)) {
            Log.w(TAG, "cannot open the screen from the background: 'display over other apps' not granted")
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_FOR_STREAM, true)
        )
    }

    private fun endVideo() {
        synchronized(videoLock) {
            gop.clear(); gopBytes = 0
            video?.reset()
        }
        AvClock.reset()
        if (state.mirroring) publish(state.copy(mirroring = false))
    }

    // ---- native callbacks (native threads) -----------------------------------------------

    override fun onConnections(count: Int) {
        Log.i(TAG, "connections: $count")
        if (count == 0) {
            endVideo()
            publish(state.copy(client = null, mirroring = false, playingAudio = false))
        }
    }

    override fun onClient(name: String, model: String, deviceId: String) {
        Log.i(TAG, "client $name ($model) $deviceId")
        publish(state.copy(client = name))
    }

    override fun onVideoFormat(h265: Boolean, width: Int, height: Int) {
        synchronized(videoLock) {
            this.h265 = h265; videoW = width; videoH = height
            video?.setFormat(h265, width, height)
        }
        if (!state.mirroring) {
            publish(state.copy(mirroring = true))
            main.post { openScreen() }
        }
    }

    override fun onVideoFrame(data: ByteArray, ptsUs: Long) {
        synchronized(videoLock) {
            if (Nal.paramSetsEnd(data, h265) > 0) { gop.clear(); gopBytes = 0 }
            if (gopBytes + data.size <= MAX_GOP_BYTES) {
                gop.add(data); gopBytes += data.size
            } else {
                gop.clear(); gopBytes = 0 // too long since a key frame; wait for the next one
            }
            video?.submit(data, ptsUs)
        }
    }

    override fun onVideoReset() = endVideo()

    override fun onVideoFlush() {
        synchronized(videoLock) { video?.reset() }
    }

    override fun onAudioFormat(ct: Int, samplesPerFrame: Int) {
        audio?.setFormat(ct)
        publish(state.copy(playingAudio = true))
    }

    override fun onAudioCompressed(data: ByteArray, ptsUs: Long, playAtUs: Long) {
        audio?.submitCompressed(data, ptsUs, playAtUs)
    }

    override fun onAudioPcm(data: ByteArray, ptsUs: Long, playAtUs: Long) {
        audio?.submitPcm(data, ptsUs, playAtUs)
    }

    override fun onAudioFlush() {
        audio?.flush()
    }

    override fun onVolume(gain: Float) {
        audio?.setVolume(gain)
    }

    companion object {
        private const val TAG = "AirPlayService"
        private const val CHANNEL = "receiver"
        private const val NOTIFICATION_ID = 1
        private const val MAX_GOP_BYTES = 24L * 1024 * 1024

        @Volatile var instance: ReceiverService? = null
            private set

        fun start(context: Context) {
            val i = Intent(context, ReceiverService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }
    }
}
