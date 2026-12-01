package com.pavliha.camview

import java.io.ByteArrayOutputStream

object Nal {
    val START = byteArrayOf(0, 0, 0, 1)

    fun type(codec: VideoCodec, nal: ByteArray): Int =
        if (codec == VideoCodec.H264) nal[0].toInt() and 0x1f else (nal[0].toInt() shr 1) and 0x3f

    /** IDR for H.264, any IRAP (BLA/IDR/CRA) for H.265. */
    fun isKey(codec: VideoCodec, type: Int): Boolean =
        if (codec == VideoCodec.H264) type == 5 else type in 16..21

    fun isParamSet(codec: VideoCodec, type: Int): Boolean =
        if (codec == VideoCodec.H264) type == 7 || type == 8 else type in 32..34
}

/**
 * Turns RTP payloads (RFC 6184 / RFC 7798) into access units: lists of NAL units without start codes.
 * An access unit is emitted on the marker bit, or when the RTP timestamp changes.
 */
class Depacketizer(
    private val codec: VideoCodec,
    private val onAccessUnit: (List<ByteArray>, Long) -> Unit,
) {
    private val nals = ArrayList<ByteArray>()
    private val fragment = ByteArrayOutputStream()
    private var fragmentActive = false
    private var currentTs = -1L
    private var lastSeq = -1
    private var broken = false

    fun push(p: ByteArray, off: Int, len: Int, ts: Long, marker: Boolean, seq: Int) {
        if (lastSeq >= 0 && seq != ((lastSeq + 1) and 0xffff)) {
            broken = true
            fragmentActive = false
        }
        lastSeq = seq
        if (currentTs >= 0 && ts != currentTs) flush()
        currentTs = ts
        if (codec == VideoCodec.H264) h264(p, off, len) else h265(p, off, len)
        if (marker) flush()
    }

    private fun flush() {
        if (nals.isNotEmpty() && !broken) onAccessUnit(ArrayList(nals), currentTs)
        nals.clear()
        broken = false
        fragmentActive = false
    }

    private fun h264(p: ByteArray, off: Int, len: Int) {
        if (len < 1) return
        when (p[off].toInt() and 0x1f) {
            in 1..23 -> nals += p.copyOfRange(off, off + len)
            24 -> aggregate(p, off + 1, off + len) // STAP-A
            28 -> { // FU-A
                if (len < 2) return
                val h = p[off + 1].toInt() and 0xff
                val header = byteArrayOf(((p[off].toInt() and 0xe0) or (h and 0x1f)).toByte())
                fragment(p, off + 2, off + len, (h and 0x80) != 0, (h and 0x40) != 0, header)
            }
        }
    }

    private fun h265(p: ByteArray, off: Int, len: Int) {
        if (len < 2) return
        when ((p[off].toInt() shr 1) and 0x3f) {
            in 0..47 -> nals += p.copyOfRange(off, off + len)
            48 -> aggregate(p, off + 2, off + len) // AP
            49 -> { // FU
                if (len < 3) return
                val h = p[off + 2].toInt() and 0xff
                val header = byteArrayOf(
                    ((p[off].toInt() and 0x81) or ((h and 0x3f) shl 1)).toByte(),
                    p[off + 1],
                )
                fragment(p, off + 3, off + len, (h and 0x80) != 0, (h and 0x40) != 0, header)
            }
        }
    }

    private fun aggregate(p: ByteArray, from: Int, to: Int) {
        var i = from
        while (i + 2 <= to) {
            val size = ((p[i].toInt() and 0xff) shl 8) or (p[i + 1].toInt() and 0xff)
            i += 2
            if (size == 0 || i + size > to) break
            nals += p.copyOfRange(i, i + size)
            i += size
        }
    }

    private fun fragment(p: ByteArray, from: Int, to: Int, start: Boolean, end: Boolean, header: ByteArray) {
        if (start) {
            fragment.reset()
            fragment.write(header)
            fragmentActive = true
        }
        if (!fragmentActive) return
        fragment.write(p, from, to - from)
        if (end) {
            nals += fragment.toByteArray()
            fragmentActive = false
        }
    }
}
