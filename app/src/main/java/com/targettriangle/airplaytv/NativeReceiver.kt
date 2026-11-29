package com.targettriangle.airplaytv

/** Callbacks from the native AirPlay core. Called on native threads; keep them quick. */
interface ReceiverListener {
    fun onLog(level: Int, message: String) {}
    fun onConnections(count: Int)
    fun onVideoFormat(h265: Boolean, width: Int, height: Int)
    /** Annex-B access unit; parameter sets are prepended to key frames. */
    fun onVideoFrame(data: ByteArray, ptsUs: Long)
    /** type: UxPlay reset_type_t (0 new client took over, 1 mirroring ended, 2 casting ended,
     *  3 casting reached the end, 4 casting is starting, 5 mirroring switches to casting), -1 connection reset. */
    fun onVideoReset(type: Int)
    fun onVideoFlush()
    /** ct: 2 = ALAC (decoded natively, arrives as PCM), 4 = AAC-LC, 8 = AAC-ELD. */
    fun onAudioFormat(ct: Int, samplesPerFrame: Int)
    /**
     * ptsUs: sender clock. playAtUs: when the sender wants it out of the speaker, in
     * System.nanoTime() microseconds (from AirPlay's clock sync), or 0 if not known yet.
     */
    fun onAudioCompressed(data: ByteArray, ptsUs: Long, playAtUs: Long)
    /** 44.1 kHz, stereo, 16-bit little-endian PCM. */
    fun onAudioPcm(data: ByteArray, ptsUs: Long, playAtUs: Long)
    fun onAudioFlush()
    /** Linear gain 0..1. */
    fun onVolume(gain: Float)
    fun onClient(name: String, model: String, deviceId: String)

    /** Show this PIN on screen: a new device is pairing. */
    fun onPin(pin: String)

    /** Video casting: play this HLS URL (served by the receiver itself) from [startSeconds]. */
    fun onVideoPlay(url: String, startSeconds: Float)
    fun onVideoScrub(seconds: Float)
    /** 0 = pause, 1 = play. */
    fun onVideoRate(rate: Float)
    fun onVideoStop()
    /** The sender is replacing the video: return the current position in seconds. */
    fun onPlaylistRemove(): Float
    /**
     * Polled by the sender for its progress bar: [duration, position, seekStart, seekDuration,
     * rate, bufferEmpty, bufferFull] in seconds (flags 0/1); duration < 0 = finished; null = unknown.
     */
    fun playbackInfo(): DoubleArray?

    /** DMAP listing with now-playing tags (minm, asar, asal). */
    fun onMetadata(dmap: ByteArray)
    /** Cover art image bytes; empty to clear. */
    fun onCoverArt(image: ByteArray)
}

object NativeReceiver {
    init {
        System.loadLibrary("airplaytv")
        nativeSetDebug(BuildConfig.DEBUG)
    }

    /** Returns the listening port, or a negative error code. */
    fun start(
        name: String,
        deviceId: String,
        hwAddr: ByteArray,
        keyFile: String,
        width: Int,
        height: Int,
        fps: Int,
        h265: Boolean,
        pinMode: Int,
        videoCasting: Boolean,
        language: String,
        listener: ReceiverListener,
    ): Int = nativeStart(name, deviceId, hwAddr, keyFile, width, height, fps, h265, pinMode, videoCasting, language, listener)

    fun stop() = nativeStop()

    /** Drop every connected sender. */
    fun disconnect() = nativeDisconnect()

    @JvmStatic private external fun nativeStart(
        name: String, deviceId: String, hwAddr: ByteArray, keyFile: String,
        width: Int, height: Int, fps: Int, h265: Boolean, pinMode: Int, hls: Boolean, lang: String,
        listener: ReceiverListener,
    ): Int

    @JvmStatic private external fun nativeStop()

    @JvmStatic private external fun nativeDisconnect()

    @JvmStatic private external fun nativeSetDebug(debug: Boolean)
}
