package com.targettriangle.airplaytv

import kotlin.math.abs

/**
 * Playout clock for mirroring. Each stream (video, audio) maps its sender timestamps onto local
 * time with its own offset, min(arrival - senderTime): senders do not reliably stamp audio and
 * video from the same clock (a Mac's audio was ~213 s off its video), but in live mirroring
 * both are sent as they are captured, so "fastest arrival" is a common reference.
 * A sample is presented at senderTime + offset + delay, the same delay for both streams: a
 * jitter buffer that grows when the TV's audio output needs more time, and shrinks again.
 * All times are microseconds; local time is System.nanoTime() / 1000.
 */
object AvClock {
    private const val MIN_DELAY_US = 100_000L
    private const val MAX_DELAY_US = 500_000L

    private class Mapping {
        var offsetUs = Long.MAX_VALUE
        var lastSenderUs = 0L

        fun observe(senderUs: Long, now: Long) {
            if (senderUs <= 0) return
            // A jump in the sender clock (new session, new stream) restarts the mapping.
            if (lastSenderUs != 0L && abs(senderUs - lastSenderUs) > 5_000_000L) offsetUs = Long.MAX_VALUE
            lastSenderUs = senderUs
            val o = now - senderUs
            // Creep forward ~60 us/s so clock drift cannot strand the mapping in the past.
            if (o < offsetUs) offsetUs = o else offsetUs += 1
        }

        fun reset() { offsetUs = Long.MAX_VALUE; lastSenderUs = 0L }
    }

    private val video = Mapping()
    private val audio = Mapping()
    @Volatile private var lastVideoLocalUs = 0L
    @Volatile var delayUs = MIN_DELAY_US
        private set

    /** User A/V sync adjustment: positive delays sound, negative delays the picture. */
    @Volatile var syncOffsetUs = 0L

    fun nowUs() = System.nanoTime() / 1000

    /** Mirroring video arrived recently. */
    fun videoActive() = nowUs() - lastVideoLocalUs < 2_000_000L

    @Synchronized fun onVideo(senderUs: Long) {
        val now = nowUs()
        lastVideoLocalUs = now
        video.observe(senderUs, now)
    }

    @Synchronized fun onAudio(senderUs: Long) = audio.observe(senderUs, nowUs())

    @Synchronized fun videoAtUs(senderUs: Long): Long? = at(video, senderUs)
    @Synchronized fun audioAtUs(senderUs: Long): Long? = at(audio, senderUs)

    private fun at(m: Mapping, senderUs: Long): Long? =
        if (m.offsetUs == Long.MAX_VALUE || senderUs <= 0) null
        else senderUs + m.offsetUs + delayUs + (if (m === video) maxOf(0L, -syncOffsetUs) else 0L)

    /** Audio could not get out in time: everything waits [extraUs] longer from now on. */
    @Synchronized fun needMoreDelay(extraUs: Long) {
        delayUs = (delayUs + extraUs).coerceAtMost(MAX_DELAY_US)
    }

    /** Audio has kept up comfortably for a while: give back some delay (latency). */
    @Synchronized fun lessDelay(stepUs: Long): Boolean {
        if (delayUs <= MIN_DELAY_US) return false
        delayUs = (delayUs - stepUs).coerceAtLeast(MIN_DELAY_US)
        return true
    }

    /** Audio timestamps stopped making sense (way behind): re-anchor audio on arrival. */
    @Synchronized fun resetAudio() = audio.reset()

    @Synchronized fun reset() {
        video.reset()
        audio.reset()
        delayUs = MIN_DELAY_US
    }
}
