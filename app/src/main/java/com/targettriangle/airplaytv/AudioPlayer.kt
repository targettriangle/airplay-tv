package com.targettriangle.airplaytv

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Plays AirPlay audio: AAC-ELD (mirroring) and AAC-LC through MediaCodec, ALAC/PCM as
 * already-decoded PCM. 44.1 kHz stereo 16-bit throughout.
 */
class AudioPlayer {
    /**
     * timeUs is either a sender-clock timestamp, presented via [AvClock] (mirroring: audio
     * follows the video clock), or, when [absolute], a local System.nanoTime() microsecond
     * deadline from AirPlay's clock sync (audio-only: the phone delays its own video to match).
     */
    private class Packet(val data: ByteArray, val compressed: Boolean, val timeUs: Long, val absolute: Boolean)

    private val queue = ArrayBlockingQueue<Packet>(QUEUE_SIZE)
    @Volatile private var running = true
    @Volatile private var ct = 0
    @Volatile private var formatChanged = false
    @Volatile private var flushRequested = false
    @Volatile private var gain = 1f
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null
    private val info = MediaCodec.BufferInfo()
    private var pcmScratch = ByteArray(8192)

    private val thread = Thread(::loop, "audio-player").apply {
        priority = Thread.MAX_PRIORITY
        start()
    }

    fun setFormat(compressionType: Int) {
        ct = compressionType
        resetBufferRequested = true
        formatChanged = true
        queue.clear()
    }

    fun submitCompressed(data: ByteArray, senderUs: Long, playAtUs: Long) = submit(data, true, senderUs, playAtUs)

    fun submitPcm(data: ByteArray, senderUs: Long, playAtUs: Long) = submit(data, false, senderUs, playAtUs)

    private fun submit(data: ByteArray, compressed: Boolean, senderUs: Long, playAtUs: Long) {
        val absolute = playAtUs > 0 && !AvClock.videoActive()
        // Mirroring: senders do not reliably timestamp audio (a Mac's did not advance at all),
        // but they send it live, as they send video. So audio plays at arrival + the same delay
        // video gets after its fastest arrival.
        offer(Packet(data, compressed, if (absolute) playAtUs else AvClock.nowUs(), absolute))
    }

    fun flush() {
        queue.clear()
        flushRequested = true
    }

    fun setVolume(g: Float) {
        gain = g
        track?.setVolume(g)
    }

    fun release() {
        running = false
        thread.interrupt()
        thread.join(1000)
    }

    private fun offer(p: Packet) {
        if (!queue.offer(p)) {
            overflowed++
            queue.poll() // drop the oldest packet rather than build latency
            queue.offer(p)
        }
    }

    private fun loop() {
        try {
            ensureTrack()
            while (running) {
                if (resetBufferRequested) {
                    resetBufferRequested = false
                    track?.let { trackFrames = it.setBufferSizeInFrames(START_BUFFER_FRAMES); underruns = it.underrunCount }
                }
                if (formatChanged) {
                    formatChanged = false
                    releaseCodec()
                    if (ct == 4 || ct == 8) createCodec(ct)
                }
                if (flushRequested) {
                    flushRequested = false
                    track?.release(); track = null; framesWritten = 0; lateRun = 0
                    ensureTrack()
                    try { codec?.flush() } catch (_: Exception) {}
                }
                val p = queue.poll(20, TimeUnit.MILLISECONDS)
                if (p != null) {
                    absoluteMode = p.absolute
                    if (p.compressed) decode(p.data, p.timeUs) else write(p.data, p.data.size, p.timeUs, p.absolute)
                }
                drain()
            }
        } catch (_: InterruptedException) {
        } finally {
            releaseCodec()
            track?.release()
            track = null
        }
    }

    private fun ensureTrack() {
        if (track != null) return
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(min * 2, 16 * 1024))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also {
                it.setVolume(gain)
                // Keep our own share of the output latency small and fixed: a sender's burst at
                // session start would otherwise sit in the buffer (audio behind video) for good.
                trackFrames = it.setBufferSizeInFrames(START_BUFFER_FRAMES)
                underruns = it.underrunCount
                it.play()
            }
    }

    private fun createCodec(ct: Int) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
            val eld = ct == 8
            setInteger(MediaFormat.KEY_AAC_PROFILE,
                if (eld) MediaCodecInfo.CodecProfileLevel.AACObjectELD else MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_IS_ADTS, 0)
            // AudioSpecificConfig: ELD 44.1 kHz stereo 480 spf, or LC 44.1 kHz stereo.
            val asc = if (eld) byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00) else byteArrayOf(0x12, 0x10)
            setByteBuffer("csd-0", ByteBuffer.wrap(asc))
        }
        try {
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(format, null, null, 0)
                it.start()
                Log.i(TAG, "AAC decoder ${it.name} for ct=$ct")
            }
        } catch (e: Exception) {
            Log.e(TAG, "could not create AAC decoder", e)
            codec = null
        }
    }

    private fun decode(data: ByteArray, senderUs: Long) {
        val c = codec ?: return
        try {
            val index = c.dequeueInputBuffer(10_000)
            if (index < 0) return
            val buf = c.getInputBuffer(index) ?: return
            buf.clear()
            buf.put(data)
            c.queueInputBuffer(index, 0, data.size, senderUs, 0)
        } catch (e: IllegalStateException) {
            Log.e(TAG, "AAC decode failed", e)
            releaseCodec()
            createCodec(ct)
        }
    }

    private fun drain() {
        val c = codec ?: return
        try {
            while (true) {
                val index = c.dequeueOutputBuffer(info, 0)
                if (index < 0) return
                val out = c.getOutputBuffer(index)
                if (out != null && info.size > 0) {
                    if (pcmScratch.size < info.size) pcmScratch = ByteArray(info.size)
                    out.position(info.offset)
                    out.get(pcmScratch, 0, info.size)
                    write(pcmScratch, info.size, info.presentationTimeUs, absoluteMode)
                }
                c.releaseOutputBuffer(index, false)
            }
        } catch (e: IllegalStateException) {
            Log.e(TAG, "AAC drain failed", e)
        }
    }

    @Volatile private var absoluteMode = false
    private var lastLateUs = 0L
    private var framesWritten = 0L
    private var lateRun = 0
    private var lateMinUs = Long.MAX_VALUE
    private val timestamp = AudioTimestamp()
    @Volatile private var overflowed = 0
    private var lastAudioLog = 0L
    private var trackFrames = 0
    @Volatile private var resetBufferRequested = false
    private var underruns = 0
    private var mirrorWritten = 0
    private var mirrorSkipped = 0
    private var lastMirrorLog = 0L

    /** Grow the output buffer if the small one runs dry on this device. */
    private fun adaptBuffer(t: AudioTrack) {
        val u = t.underrunCount
        // Only underruns while audio is flowing (about 92 packets/s for 2 s) mean the buffer is
        // too small; pauses in the sender's audio count as underruns too and must not grow it.
        val flowing = mirrorWritten >= 150 && queue.isNotEmpty()
        if (u > underruns && flowing && trackFrames < minOf(MAX_BUFFER_FRAMES, t.bufferCapacityInFrames)) {
            trackFrames = t.setBufferSizeInFrames(trackFrames + 1024)
            Log.i(TAG, "audio underrun: output buffer now $trackFrames frames")
        }
        underruns = u
    }

    private fun logMirror() {
        track?.let { adaptBuffer(it) }
        val now = System.nanoTime()
        if (!BuildConfig.DEBUG || now - lastMirrorLog < 2_000_000_000L) return
        lastMirrorLog = now
        Log.i(TAG, "mirror audio 2s: written=$mirrorWritten skipped=$mirrorSkipped queued=${queue.size} " +
                "gain=$gain delayMs=${AvClock.delayUs / 1000} bufferFrames=$trackFrames syncMs=${AvClock.syncOffsetUs / 1000}")
        mirrorWritten = 0; mirrorSkipped = 0
    }

    private fun logAudio(aheadUs: Long, pendingUs: Long) {
        val now = System.nanoTime()
        if (!BuildConfig.DEBUG || now - lastAudioLog < 2_000_000_000L) return
        lastAudioLog = now
        Log.i(TAG, "audio-only: due in ${aheadUs / 1000} ms, in output ${pendingUs / 1000} ms, " +
                "queued ${queue.size}, overflowed $overflowed, droppedLate $stats")
    }
    private var stats = 0

    /** Writes PCM so that it leaves the speaker at its target time. */
    private fun write(pcm: ByteArray, size: Int, timeUs: Long, absolute: Boolean) {
        ensureTrack()
        val t = track ?: return
        val target = if (absolute) timeUs.takeIf { it > 0 }
            else timeUs + AvClock.delayUs + maxOf(0L, AvClock.syncOffsetUs)
        if (target != null && absolute) {
            val early = target - (AvClock.nowUs() + pendingUs(t))
            logAudio(target - AvClock.nowUs(), pendingUs(t))
            if (early > EARLY_TOLERANCE_US) {
                try { Thread.sleep(minOf(early, 500_000L) / 1000) } catch (_: InterruptedException) { return }
            } else if (early < -LATE_TOLERANCE_US) {
                // Past its deadline: the phone is already showing this moment. Skip it to catch up.
                stats++
                if (stats % 50 == 1) Log.i(TAG, "audio-only: dropped late audio (${-early / 1000} ms late)")
                return
            }
        } else if (target != null) {
            // Mirroring: paced by arrival time alone (target = arrival + the shared delay), with no
            // reliance on the TV reporting how much audio it holds: on this Panasonic the
            // playback head did not advance, so buffer-based pacing skipped all audio.
            val wait = target - AvClock.nowUs()
            if (wait > 2_000L) {
                try { Thread.sleep(minOf(wait, 500_000L) / 1000) } catch (_: InterruptedException) { return }
            } else if (-wait > MIRROR_SKIP_LATE_US) {
                mirrorSkipped++ // far behind real time (stall or burst): drop to catch up
                logMirror()
                return
            }
        }
        t.write(pcm, 0, size)
        framesWritten += size / 4
        if (!absolute) { mirrorWritten++; logMirror() }
    }

    /** Audio written to the track but not yet consumed by the mixer (excludes hardware latency). */
    private fun bufferedUs(t: AudioTrack): Long =
        (framesWritten - (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL)).coerceAtLeast(0) * 1_000_000L / RATE

    /** Microseconds until a sample written now reaches the speaker (includes hardware latency). */
    private fun pendingUs(t: AudioTrack): Long {
        val now = System.nanoTime()
        val played = if (t.getTimestamp(timestamp)) {
            timestamp.framePosition + (now - timestamp.nanoTime) * RATE / 1_000_000_000L
        } else {
            t.playbackHeadPosition.toLong()
        }
        return (framesWritten - played).coerceAtLeast(0) * 1_000_000L / RATE
    }

    private fun releaseCodec() {
        codec?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        codec = null
    }

    companion object {
        private const val TAG = "AudioPlayer"
        private const val RATE = 44100
        // Audio-only AirPlay arrives ~2 s ahead of its play time and waits here: hold ~8 s.
        private const val QUEUE_SIZE = 1024
        private const val EARLY_TOLERANCE_US = 15_000L
        private const val LATE_TOLERANCE_US = 40_000L
        private const val LATE_RUN = 10
        /** ~46 ms at 44.1 kHz; grows on underruns. */
        private const val START_BUFFER_FRAMES = 2048
        /** ~93 ms: never let our own buffer add more than this to the sound's delay. */
        private const val MAX_BUFFER_FRAMES = 4096
        /** Mirroring audio this far behind its arrival-based time is dropped. */
        private const val MIRROR_SKIP_LATE_US = 150_000L
        /** More of our own audio queued than this means lateness is ours to fix by skipping. */
        private const val SELF_BUFFER_US = 40_000L
        /** More late than this is a timestamp problem, not output latency. */
        private const val MAX_SANE_LATE_US = 1_000_000L
    }
}
