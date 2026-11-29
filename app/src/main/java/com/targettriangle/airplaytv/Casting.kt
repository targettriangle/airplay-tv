package com.targettriangle.airplaytv

/**
 * Shared between [ReceiverService] (native callbacks, on native threads) and [PlayerActivity]
 * (ExoPlayer, main thread) for AirPlay video casting.
 */
object Casting {
    interface Controller {
        fun load(url: String, startSeconds: Float)
        fun seekTo(seconds: Float)
        fun setPlaying(playing: Boolean)
        fun stop()
    }

    /** A cast waiting for the player screen to open. */
    @Volatile var pendingUrl: String? = null
    @Volatile var pendingStart: Float = 0f

    /** The open player, if any (set and cleared on the main thread). */
    @Volatile var controller: Controller? = null

    /** Latest playback snapshot for the sender's progress bar (see ReceiverListener.playbackInfo). */
    @Volatile var info: DoubleArray? = null
    @Volatile var positionSeconds: Float = 0f
}

/** Now-playing details for audio AirPlay, from DMAP metadata. */
data class NowPlaying(val title: String?, val artist: String?, val album: String?)

object Dmap {
    /** Parses an "mlit" listing: 4-byte tag, 4-byte big-endian length, payload; nested once. */
    fun parse(buf: ByteArray): NowPlaying {
        val tags = HashMap<String, String>()
        fun walk(from: Int, to: Int) {
            var i = from
            while (i + 8 <= to) {
                val tag = String(buf, i, 4, Charsets.US_ASCII)
                val len = ((buf[i + 4].toInt() and 0xFF) shl 24) or ((buf[i + 5].toInt() and 0xFF) shl 16) or
                        ((buf[i + 6].toInt() and 0xFF) shl 8) or (buf[i + 7].toInt() and 0xFF)
                val start = i + 8
                if (len < 0 || start + len > to) return
                if (tag == "mlit") walk(start, start + len)
                else if (tag in setOf("minm", "asar", "asal")) tags[tag] = String(buf, start, len, Charsets.UTF_8)
                i = start + len
            }
        }
        walk(0, buf.size)
        return NowPlaying(tags["minm"], tags["asar"], tags["asal"])
    }
}
