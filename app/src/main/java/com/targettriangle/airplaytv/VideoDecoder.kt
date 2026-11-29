package com.targettriangle.airplaytv

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Decodes the mirrored H.264/H.265 stream straight onto a Surface, rendering every frame
 * as soon as it is decoded (no clock sync: lowest latency for screen mirroring).
 */
class VideoDecoder(
    private val surface: Surface,
    refreshRateHz: Float,
    private val onSize: (width: Int, height: Int) -> Unit,
    private val onFirstFrame: () -> Unit,
) {
    private class Frame(val data: ByteArray, val ptsUs: Long)

    private val queue = ArrayBlockingQueue<Frame>(QUEUE_SIZE)
    @Volatile private var running = true
    @Volatile private var h265 = false
    @Volatile private var width = 1920
    @Volatile private var height = 1080
    @Volatile private var resetRequested = false
    private var codec: MediaCodec? = null
    private var paramSets: ByteArray? = null
    private var configured: Triple<Boolean, Int, Int>? = null
    private var waitForKeyFrame = true
    private var renderedSinceConfigure = false
    private val info = MediaCodec.BufferInfo()

    private val vsync = Vsync(refreshRateHz)
    private var lastSlotNs = 0L
    /** A frame taken off the queue that is not due for decoding yet. */
    private var pending: Frame? = null

    private val thread = Thread(::loop, "video-decoder").apply { start() }

    /** Codec and size as announced by the sender; the next key frame (re)configures the decoder. */
    fun setFormat(isH265: Boolean, w: Int, h: Int) {
        if (w > 0 && h > 0) { width = w; height = h }
        if (isH265 != h265) {
            h265 = isH265
            reset()
        }
    }

    /**
     * Frames keep the sender's timestamp and are shown at [AvClock.videoAtUs]: paced by the
     * sender's clock (absorbing Wi-Fi jitter) and in step with the audio. The display is always
     * given a time in our own clock.
     */
    fun submit(data: ByteArray, ptsUs: Long) {
        stats.received++
        AvClock.onVideo(ptsUs)
        val frame = Frame(data, ptsUs)
        if (!queue.offer(frame)) {
            // Decoder is falling behind: drop the backlog and resume at the next key frame.
            stats.overflow += queue.size
            queue.clear()
            synchronized(this) { waitForKeyFrame = true }
            queue.offer(frame)
        }
    }

    /** For replaying buffered frames: waits for queue space instead of dropping. */
    fun submitBlocking(data: ByteArray) {
        stats.received++
        // Replayed frames are old: timestamp 0 shows them as fast as they decode.
        queue.put(Frame(data, 0))
    }

    private class Stats {
        var received = 0; var queued = 0; var noInput = 0; var skipped = 0; var overflow = 0; var rendered = 0; var late = 0; var dropped = 0
        var since = System.nanoTime()
    }
    private val stats = Stats()

    private fun logStats() {
        val now = System.nanoTime()
        if (!BuildConfig.DEBUG || now - stats.since < 2_000_000_000L) return
        with(stats) {
            Log.i(TAG, "2s: received=$received queued=$queued rendered=$rendered noInputBuffer=$noInput " +
                    "waitingForKeyFrame=$skipped overflowDropped=$overflow late=$late droppedToCatchUp=$dropped avDelayMs=${AvClock.delayUs / 1000}")
            received = 0; queued = 0; noInput = 0; skipped = 0; overflow = 0; rendered = 0; late = 0; dropped = 0; since = now
        }
    }

    /** Drop the decoder; the next key frame reconfigures it. */
    fun reset() {
        queue.clear()
        resetRequested = true
    }

    fun release() {
        running = false
        thread.interrupt()
        thread.join(1000)
        vsync.release()
    }

    private fun loop() {
        try {
            while (running) {
                if (resetRequested) {
                    resetRequested = false
                    pending = null
                    releaseCodec()
                }
                val frame = pending ?: queue.poll(4, TimeUnit.MILLISECONDS)
                if (frame != null) {
                    // Hold compressed frames until shortly before they are due, so the decoder
                    // never builds a backlog of decoded pictures waiting for their time.
                    val due = AvClock.videoAtUs(frame.ptsUs)
                    val waitUs = if (due == null) 0L else due - AvClock.nowUs() - DECODE_LEAD_US
                    if (waitUs > 0) {
                        pending = frame
                        drain()
                        Thread.sleep(minOf(waitUs / 1000, 4L).coerceAtLeast(1L))
                        continue
                    }
                    pending = null
                    decode(frame)
                }
                drain()
                logStats()
            }
        } catch (_: InterruptedException) {
        } finally {
            releaseCodec()
        }
    }

    private fun decode(frame: Frame) {
        val data = frame.data
        val psEnd = Nal.paramSetsEnd(data, h265)
        val isKey = psEnd > 0 || Nal.hasKeyFrame(data, h265)
        if (psEnd > 0) {
            val ps = data.copyOfRange(0, psEnd)
            // Senders repeat (slightly varying) parameter sets with every key frame; decoders take
            // those inline. Only a new codec or size (rotation) needs a fresh decoder.
            if (codec == null || configured != Triple(h265, width, height)) {
                // (releaseCodec() re-arms waitForKeyFrame, so this must come before the check below.)
                releaseCodec()
                paramSets = ps
                configure(ps)
            }
        }
        synchronized(this) {
            if (waitForKeyFrame && !isKey) { stats.skipped++; return }
            waitForKeyFrame = false
        }
        val c = codec ?: return
        try {
            val index = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (index < 0) { stats.noInput++; return } // decoder busy: drop this frame
            val buf = c.getInputBuffer(index) ?: return
            buf.clear()
            if (data.size > buf.capacity()) {
                Log.w(TAG, "frame ${data.size} bytes exceeds input buffer ${buf.capacity()}")
                c.queueInputBuffer(index, 0, 0, frame.ptsUs, 0)
                return
            }
            buf.put(data)
            c.queueInputBuffer(index, 0, data.size, frame.ptsUs, 0)
            stats.queued++
        } catch (e: IllegalStateException) {
            Log.e(TAG, "decoder failed, resetting", e)
            releaseCodec()
            synchronized(this) { waitForKeyFrame = true }
        }
    }

    private fun drain() {
        val c = codec ?: return
        try {
            while (true) {
                val index = c.dequeueOutputBuffer(info, 0)
                when {
                    index >= 0 -> {
                        val at = releaseTimeNs(AvClock.videoAtUs(info.presentationTimeUs)?.times(1000))
                        if (at == null) {
                            c.releaseOutputBuffer(index, false)
                            stats.dropped++
                            continue
                        }
                        c.releaseOutputBuffer(index, at)
                        stats.rendered++
                        if (!renderedSinceConfigure) {
                            renderedSinceConfigure = true
                            onFirstFrame()
                        }
                    }
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportSize(c.outputFormat)
                    else -> return
                }
            }
        } catch (e: IllegalStateException) {
            Log.e(TAG, "drain failed", e)
            releaseCodec()
            synchronized(this) { waitForKeyFrame = true }
        }
    }

    /**
     * When to release a decoded frame so it appears at its own vsync: the vsync nearest its
     * target, but always after the previous frame's. Returns null to drop the frame when it has
     * fallen more than two refreshes behind (catching up beats a growing delay).
     */
    private fun releaseTimeNs(targetNs: Long?): Long? {
        val now = System.nanoTime()
        val period = vsync.periodNs
        var target = targetNs ?: now
        if (target > now + MAX_WAIT_NS) target = now // mapping went wrong: never stall
        if (target < now) { target = now; stats.late++ }
        val base = vsync.lastVsyncNs
        if (base == 0L) return target
        val wanted = base + Math.floorDiv(target - base + period / 2, period) * period
        var slot = maxOf(wanted, base + period * ((now - base) / period + 1))
        if (slot <= lastSlotNs) slot = lastSlotNs + period
        if (slot - wanted > 2 * period) return null
        lastSlotNs = slot
        // SurfaceFlinger shows a buffer at the first vsync at or after its timestamp.
        return slot - period * 8 / 10
    }

    private fun configure(ps: ByteArray) {
        val w = width
        val h = height
        val mime = if (h265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, w, h).apply {
            Nal.csd(ps, h265).forEachIndexed { i, b -> setByteBuffer("csd-$i", java.nio.ByteBuffer.wrap(b)) }
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
            if (android.os.Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            // MediaTek / vendor low-latency hints; ignored where unsupported.
            setInteger("vendor.low-latency.enable", 1)
            setInteger("low-latency", 1)
        }
        try {
            val c = MediaCodec.createDecoderByType(mime)
            c.configure(format, surface, null, 0)
            c.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            c.start()
            codec = c
            configured = Triple(h265, w, h)
            renderedSinceConfigure = false
            Log.i(TAG, "configured ${c.name} $mime ${w}x$h")
            onSize(w, h)
        } catch (e: Exception) {
            Log.e(TAG, "could not configure decoder", e)
            codec = null
        }
    }

    private fun reportSize(f: MediaFormat) {
        var w = f.getInteger(MediaFormat.KEY_WIDTH)
        var h = f.getInteger(MediaFormat.KEY_HEIGHT)
        if (f.containsKey("crop-right") && f.containsKey("crop-left")) {
            w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1
        }
        if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) {
            h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
        }
        onSize(w, h)
    }

    private fun releaseCodec() {
        codec?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        codec = null
        paramSets = null
        configured = null
        synchronized(this) { waitForKeyFrame = true }
    }

    companion object {
        private const val TAG = "VideoDecoder"
        /** ~2 s at 60 fps: enough to hold frames for the largest A/V delay without overflowing. */
        private const val QUEUE_SIZE = 120
        private const val INPUT_TIMEOUT_US = 50_000L
        /** Feed a frame to the decoder this long before it is due on screen. */
        private const val DECODE_LEAD_US = 35_000L
        private const val MAX_WAIT_NS = 500_000_000L
    }
}
