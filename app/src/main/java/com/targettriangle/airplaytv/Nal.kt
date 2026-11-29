package com.targettriangle.airplaytv

/** Minimal Annex-B helpers for the access units UxPlay hands over (4-byte start codes). */
object Nal {
    /** Offsets of each NAL payload (just past its start code). */
    fun starts(data: ByteArray): List<Int> {
        val out = ArrayList<Int>()
        var i = 0
        while (i + 3 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) { out += i + 3; i += 3; continue }
                if (data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) { out += i + 4; i += 4; continue }
            }
            i++
        }
        return out
    }

    fun type(data: ByteArray, payload: Int, h265: Boolean): Int {
        val b = data[payload].toInt() and 0xFF
        return if (h265) (b shr 1) and 0x3F else b and 0x1F
    }

    private fun isParamSet(t: Int, h265: Boolean) = if (h265) t in 32..34 else t == 7 || t == 8
    private fun isKey(t: Int, h265: Boolean) = if (h265) t in 16..21 else t == 5

    private fun startCodeLen(data: ByteArray, payload: Int) =
        if (payload >= 4 && data[payload - 4].toInt() == 0) 4 else 3

    /** End offset of the leading run of parameter-set NALs (VPS/SPS/PPS), or 0 if there are none. */
    fun paramSetsEnd(data: ByteArray, h265: Boolean): Int {
        val s = starts(data)
        var end = 0
        for ((k, p) in s.withIndex()) {
            if (p >= data.size || !isParamSet(type(data, p, h265), h265)) break
            end = if (k + 1 < s.size) s[k + 1] - startCodeLen(data, s[k + 1]) else data.size
        }
        return end
    }

    fun hasKeyFrame(data: ByteArray, h265: Boolean): Boolean =
        starts(data).any { it < data.size && isKey(type(data, it, h265), h265) }

    /** MediaFormat codec-specific data: H.264 csd-0 = SPS, csd-1 = PPS; HEVC csd-0 = VPS+SPS+PPS. */
    fun csd(ps: ByteArray, h265: Boolean): List<ByteArray> {
        if (h265) return listOf(ps)
        val s = starts(ps)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for ((k, p) in s.withIndex()) {
            val begin = p - startCodeLen(ps, p)
            val end = if (k + 1 < s.size) s[k + 1] - startCodeLen(ps, s[k + 1]) else ps.size
            when (type(ps, p, false)) {
                7 -> sps = ps.copyOfRange(begin, end)
                8 -> pps = ps.copyOfRange(begin, end)
            }
        }
        return if (sps != null && pps != null) listOf(sps!!, pps!!) else emptyList()
    }
}
