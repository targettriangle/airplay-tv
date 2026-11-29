package com.targettriangle.airplaytv

/** Callbacks from the native AirPlay core. Called on native threads; keep them quick. */
interface ReceiverListener {
    fun onLog(level: Int, message: String) {}
    fun onConnections(count: Int)
    fun onVideoFormat(h265: Boolean, width: Int, height: Int)
    /** Annex-B access unit; parameter sets are prepended to key frames. */
    fun onVideoFrame(data: ByteArray, ptsUs: Long)
    fun onVideoReset()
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
}

object NativeReceiver {
    init {
        System.loadLibrary("airplaytv")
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
        listener: ReceiverListener,
    ): Int = nativeStart(name, deviceId, hwAddr, keyFile, width, height, fps, h265, listener)

    fun stop() = nativeStop()

    @JvmStatic private external fun nativeStart(
        name: String, deviceId: String, hwAddr: ByteArray, keyFile: String,
        width: Int, height: Int, fps: Int, h265: Boolean, listener: ReceiverListener,
    ): Int

    @JvmStatic private external fun nativeStop()
}
