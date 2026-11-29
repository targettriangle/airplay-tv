package com.targettriangle.airplaytv

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/**
 * Plays AirPlay video casts (the AirPlay button in YouTube and other video apps). The sender
 * hands over an HLS URL served by the receiver itself; play/pause/seek come from the sender,
 * and the playback position is reported back for its progress bar.
 */
class PlayerActivity : Activity(), Casting.Controller {
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private val main = Handler(Looper.getMainLooper())
    private var ended = false

    private val report = object : Runnable {
        override fun run() {
            publishInfo()
            main.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        player = ExoPlayer.Builder(this).build()
        view = PlayerView(this).apply {
            this.player = this@PlayerActivity.player
            useController = true
            controllerShowTimeoutMs = 2500
            keepScreenOn = true
        }
        setContentView(view)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    ended = true
                    publishInfo()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "playback failed", error)
                ended = true
                publishInfo()
            }
        })
        Casting.controller = this
        Casting.pendingUrl?.let { load(it, Casting.pendingStart) }
        Casting.pendingUrl = null
        main.post(report)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        Casting.pendingUrl?.let { load(it, Casting.pendingStart) }
        Casting.pendingUrl = null
    }

    override fun onDestroy() {
        main.removeCallbacks(report)
        if (Casting.controller === this) Casting.controller = null
        Casting.info = doubleArrayOf(-1.0, -1.0, 0.0, 0.0, 0.0, 0.0, 0.0) // tell the sender we are done
        player.release()
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        // Left via Home or another app: stop rather than play on unseen.
        if (!isFinishing) finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            ReceiverService.instance?.disconnectClients()
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---- Casting.Controller (main thread) ------------------------------------------------

    override fun load(url: String, startSeconds: Float) {
        Log.i(TAG, "loading cast from ${startSeconds}s")
        ended = false
        player.setMediaItem(MediaItem.fromUri(url), (startSeconds * 1000).toLong())
        player.prepare()
        player.playWhenReady = true
    }

    override fun seekTo(seconds: Float) = player.seekTo((seconds * 1000).toLong())

    override fun setPlaying(playing: Boolean) {
        player.playWhenReady = playing
    }

    override fun stop() {
        ended = true
        finish()
    }

    private fun publishInfo() {
        if (ended) {
            Casting.info = doubleArrayOf(-1.0, -1.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            return
        }
        val durationMs = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        val pos = player.currentPosition / 1000.0
        Casting.positionSeconds = pos.toFloat()
        if (player.playbackState == Player.STATE_IDLE) {
            Casting.info = null
            return
        }
        val buffering = player.playbackState == Player.STATE_BUFFERING
        Casting.info = doubleArrayOf(
            durationMs / 1000.0, pos, 0.0, durationMs / 1000.0,
            if (player.isPlaying) 1.0 else 0.0,
            if (buffering) 1.0 else 0.0,
            if (buffering) 0.0 else 1.0,
        )
    }

    companion object {
        private const val TAG = "AirPlayCast"
    }
}
