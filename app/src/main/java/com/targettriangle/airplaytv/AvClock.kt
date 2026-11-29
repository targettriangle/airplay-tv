package com.targettriangle.airplaytv

import kotlin.math.abs

/**
 * One playout clock for audio and video. Both streams carry timestamps from the sender's clock;
 * a sample stamped `t` is presented locally at `t + offset + delay`, where
 *  - offset maps the sender clock onto ours: min(arrival - t) over video frames (the fastest
 *    network path), creeping forward slowly so clock drift cannot strand us in the past;
 *  - delay is a jitter buffer that grows when the TV's audio output needs longer than that
 *    to get a sample out of the speaker, so video waits for audio instead of running ahead.
 * All times are microseconds; local time is System.nanoTime() / 1000.
 */
object AvClock {
    private const val MIN_DELAY_US = 100_000L
    private const val MAX_DELAY_US = 800_000L

    private var offsetUs = Long.MAX_VALUE
    private var lastSenderUs = 0L
    @Volatile private var lastVideoLocalUs = 0L
    @Volatile var delayUs = MIN_DELAY_US
        private set

    fun nowUs() = System.nanoTime() / 1000

    /** Mirroring video arrived recently: audio follows the shared video clock. */
    fun videoActive() = nowUs() - lastVideoLocalUs < 2_000_000L

    /** Call for each video frame on arrival. */
    @Synchronized fun onVideo(senderUs: Long) {
        val now = nowUs()
        lastVideoLocalUs = now
        observe(senderUs, now)
    }

    /** Call for each audio packet on arrival; only drives the mapping when there is no video. */
    @Synchronized fun onAudio(senderUs: Long) {
        val now = nowUs()
        if (now - lastVideoLocalUs > 2_000_000L) observe(senderUs, now)
    }

    private fun observe(senderUs: Long, now: Long) {
        if (senderUs <= 0) return
        // A jump in the sender clock (new session) restarts the mapping.
        if (lastSenderUs != 0L && abs(senderUs - lastSenderUs) > 5_000_000L) reset()
        lastSenderUs = senderUs
        val o = now - senderUs
        if (o < offsetUs) offsetUs = o else offsetUs += 1
    }

    /** Local time at which a sample stamped [senderUs] should be presented, or null if unknown yet. */
    @Synchronized fun presentAtUs(senderUs: Long): Long? =
        if (offsetUs == Long.MAX_VALUE || senderUs <= 0) null else senderUs + offsetUs + delayUs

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

    @Synchronized fun reset() {
        offsetUs = Long.MAX_VALUE
        lastSenderUs = 0L
        delayUs = MIN_DELAY_US
    }
}
