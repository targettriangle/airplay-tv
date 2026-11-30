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
    /** A device is pairing: show this PIN. */
    val pin: String? = null,
    val nowPlaying: NowPlaying? = null,
    val coverArt: ByteArray? = null,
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
        val settings = Settings(this)
        AvClock.syncOffsetUs = settings.avSyncMs * 1000L
        val (w, h) = displaySize(settings.resolution)
        val port = NativeReceiver.start(
            name = identity.name,
            deviceId = identity.deviceId,
            hwAddr = identity.hwAddr,
            keyFile = identity.keyFile,
            width = w, height = h, fps = 60,
            h265 = settings.h265,
            pinMode = if (settings.requirePin) 1 else 0,
            videoCasting = settings.videoCasting,
            language = java.util.Locale.getDefault().language,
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

    private fun displaySize(lines: Int): Pair<Int, Int> {
        // Ask senders for at most the chosen size: decoded in hardware and scaled up anyway.
        val dm = resources.displayMetrics
        val w = maxOf(dm.widthPixels, dm.heightPixels)
        val h = minOf(dm.widthPixels, dm.heightPixels)
        val maxW = if (lines <= 720) 1280 else 1920
        return if (w > maxW) maxW to maxW * 9 / 16 else w to h
    }

    /** Settings changed: re-advertise with the new name/options. */
    fun restartReceiver() {
        main.post {
            stopReceiver()
            startReceiver()
        }
    }

    /** Back on the remote: drop the sender. */
    fun disconnectClients() {
        Thread { NativeReceiver.disconnect() }.start()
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

    private fun openScreen() = openActivity(MainActivity::class.java)

    private fun openActivity(activity: Class<*>) {
        ScreenWaker.wake(this)
        if (Build.VERSION.SDK_INT >= 29 && !android.provider.Settings.canDrawOverlays(this)) {
            Log.w(TAG, "cannot open the screen from the background: 'display over other apps' not granted")
        }
        startActivity(
            Intent(this, activity)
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
            publish(state.copy(client = null, mirroring = false, playingAudio = false, pin = null,
                nowPlaying = null, coverArt = null))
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
            publish(state.copy(mirroring = true, pin = null))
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

    override fun onVideoReset(type: Int) {
        endVideo()
        // 2: casting ended, 3: casting reached its end.
        if (type == 2 || type == 3) main.post { Casting.controller?.stop() }
    }

    override fun onVideoFlush() {
        synchronized(videoLock) { video?.reset() }
    }

    override fun onAudioFormat(ct: Int, samplesPerFrame: Int) {
        audio?.setFormat(ct)
        publish(state.copy(playingAudio = true, pin = null))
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

    override fun onPin(pin: String) {
        Log.i(TAG, "pairing PIN requested")
        publish(state.copy(pin = pin))
        main.post { openScreen() }
        main.postDelayed({ if (state.pin == pin) publish(state.copy(pin = null)) }, 120_000)
    }

    // ---- video casting ------------------------------------------------------------------

    override fun onVideoPlay(url: String, startSeconds: Float) {
        Log.i(TAG, "cast: $url from ${startSeconds}s")
        main.post {
            val c = Casting.controller
            if (c != null) {
                c.load(url, startSeconds)
            } else {
                Casting.pendingUrl = url
                Casting.pendingStart = startSeconds
                Casting.info = null
                openActivity(PlayerActivity::class.java)
            }
        }
    }

    override fun onVideoScrub(seconds: Float) {
        main.post { Casting.controller?.seekTo(seconds) }
    }

    override fun onVideoRate(rate: Float) {
        main.post { Casting.controller?.setPlaying(rate > 0f) }
    }

    override fun onVideoStop() {
        main.post { Casting.controller?.stop() }
    }

    override fun onPlaylistRemove(): Float {
        main.post { Casting.controller?.setPlaying(false) }
        return Casting.positionSeconds
    }

    override fun playbackInfo(): DoubleArray? = Casting.info

    // ---- now playing --------------------------------------------------------------------

    override fun onMetadata(dmap: ByteArray) {
        val np = try { Dmap.parse(dmap) } catch (e: Exception) { null }
        publish(state.copy(nowPlaying = np))
    }

    override fun onCoverArt(image: ByteArray) {
        publish(state.copy(coverArt = image.takeIf { it.isNotEmpty() }))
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
