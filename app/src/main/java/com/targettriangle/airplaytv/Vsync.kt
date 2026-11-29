package com.targettriangle.airplaytv

import android.os.Handler
import android.os.HandlerThread
import android.view.Choreographer

/**
 * Tracks the display's vsync (System.nanoTime base) so frames can be given distinct vsync slots:
 * two frames released for the same refresh means one is dropped, an empty refresh means one
 * is shown twice — both are judder.
 */
class Vsync(refreshRateHz: Float) : Choreographer.FrameCallback {
    val periodNs: Long = (1_000_000_000.0 / (if (refreshRateHz > 1f) refreshRateHz else 60f)).toLong()
    @Volatile var lastVsyncNs = 0L
        private set
    @Volatile private var running = true
    private val thread = HandlerThread("vsync").apply { start() }

    init {
        Handler(thread.looper).post { Choreographer.getInstance().postFrameCallback(this) }
    }

    override fun doFrame(frameTimeNanos: Long) {
        lastVsyncNs = frameTimeNanos
        if (running) Choreographer.getInstance().postFrameCallback(this)
    }

    fun release() {
        running = false
        thread.quitSafely()
    }
}
