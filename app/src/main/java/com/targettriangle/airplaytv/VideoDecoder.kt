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
     * Frames are paced by the sender's timestamps (its clock), mapped onto ours:
     * offset = min(arrival - senderPts), i.e. the fastest network path seen. Each frame is then
     * shown at senderPts + offset + [PLAYOUT_DELAY_NS], which absorbs Wi-Fi jitter instead of
     * passing it on as judder. Timestamps given to the codec are in our clock, so the display
     * never waits on a time from the sender's clock.
     */
    fun submit(data: ByteArray, ptsUs: Long) {
        stats.received++
        val frame = Frame(data, toLocalUs(ptsUs))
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
        // Replayed frames are old: show them as fast as they decode.
        queue.put(Frame(data, System.nanoTime() / 1000 - PLAYOUT_DELAY_NS / 1000))
    }

    private var offsetUs = Long.MAX_VALUE
    private var lastSenderUs = 0L

    @Synchronized private fun toLocalUs(senderUs: Long): Long {
        val nowUs = System.nanoTime() / 1000
        if (senderUs <= 0) return nowUs
        // A jump in the sender clock (new session, seek) restarts the mapping.
        if (lastSenderUs != 0L && kotlin.math.abs(senderUs - lastSenderUs) > 5_000_000L) offsetUs = Long.MAX_VALUE
        lastSenderUs = senderUs
        val o = nowUs - senderUs
        if (o < offsetUs) offsetUs = o
        else offsetUs += 1 // creep forward ~60 us/s so clock drift cannot strand us in the past
        return senderUs + offsetUs
    }

    private class Stats {
        var received = 0; var queued = 0; var noInput = 0; var skipped = 0; var overflow = 0; var rendered = 0; var late = 0
        var since = System.nanoTime()
    }
    private val stats = Stats()

    private fun logStats() {
        val now = System.nanoTime()
        if (now - stats.since < 2_000_000_000L) return
        with(stats) {
            Log.i(TAG, "2s: received=$received queued=$queued rendered=$rendered noInputBuffer=$noInput " +
                    "waitingForKeyFrame=$skipped overflowDropped=$overflow late=$late")
            received = 0; queued = 0; noInput = 0; skipped = 0; overflow = 0; rendered = 0; late = 0; since = now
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
    }

    private fun loop() {
        try {
            while (running) {
                if (resetRequested) {
                    resetRequested = false
                    releaseCodec()
                }
                val frame = queue.poll(20, TimeUnit.MILLISECONDS)
                if (frame != null) decode(frame)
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
                        val now = System.nanoTime()
                        var at = info.presentationTimeUs * 1000 + PLAYOUT_DELAY_NS
                        if (at < now) { at = now; stats.late++ }
                        if (at > now + MAX_WAIT_NS) at = now // mapping went wrong: never stall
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
        private const val QUEUE_SIZE = 30
        private const val INPUT_TIMEOUT_US = 50_000L
        /** Jitter buffer: how far behind the fastest-arriving frame we show each frame. */
        private const val PLAYOUT_DELAY_NS = 70_000_000L
        private const val MAX_WAIT_NS = 500_000_000L
    }
}
