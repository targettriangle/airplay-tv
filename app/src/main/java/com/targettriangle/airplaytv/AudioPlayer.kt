package com.targettriangle.airplaytv

import android.media.AudioAttributes
import android.media.AudioFormat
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
    private class Packet(val data: ByteArray, val compressed: Boolean)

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
        formatChanged = true
        queue.clear()
    }

    fun submitCompressed(data: ByteArray) = offer(Packet(data, true))
    fun submitPcm(data: ByteArray) = offer(Packet(data, false))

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
            queue.poll() // drop the oldest packet rather than build latency
            queue.offer(p)
        }
    }

    private fun loop() {
        try {
            ensureTrack()
            while (running) {
                if (formatChanged) {
                    formatChanged = false
                    releaseCodec()
                    if (ct == 4 || ct == 8) createCodec(ct)
                }
                if (flushRequested) {
                    flushRequested = false
                    track?.pause(); track?.flush(); track?.play()
                    try { codec?.flush() } catch (_: Exception) {}
                }
                val p = queue.poll(20, TimeUnit.MILLISECONDS)
                if (p != null) {
                    if (p.compressed) decode(p.data) else write(p.data, p.data.size)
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

    private fun decode(data: ByteArray) {
        val c = codec ?: return
        try {
            val index = c.dequeueInputBuffer(10_000)
            if (index < 0) return
            val buf = c.getInputBuffer(index) ?: return
            buf.clear()
            buf.put(data)
            c.queueInputBuffer(index, 0, data.size, 0, 0)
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
                    write(pcmScratch, info.size)
                }
                c.releaseOutputBuffer(index, false)
            }
        } catch (e: IllegalStateException) {
            Log.e(TAG, "AAC drain failed", e)
        }
    }

    private fun write(pcm: ByteArray, size: Int) {
        ensureTrack()
        track?.write(pcm, 0, size)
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
        private const val QUEUE_SIZE = 64
    }
}
