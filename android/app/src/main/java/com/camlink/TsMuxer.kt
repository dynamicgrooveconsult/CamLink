package com.camlink

/**
 * Minimal MPEG-TS muxer: one video stream (H.264 or HEVC, Annex-B) + optional AAC (ADTS) audio.
 * Pure Kotlin (no Android dependencies).
 *
 * Output is delivered through [sink] as chunks that are a multiple of 188 bytes and at most
 * 1316 bytes (7 TS packets) – the ideal SRT/UDP payload. The buffer passed to [sink] is reused,
 * so the callback MUST copy what it needs.
 */
class TsMuxer(
    private val hevc: Boolean,
    private val hasAudio: Boolean,
    private val audioSampleRate: Int = 48000,
    private val audioChannels: Int = 2,
    private val sink: (buf: ByteArray, len: Int) -> Unit,
) {
    companion object {
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x100
        const val PID_AUDIO = 0x101
        const val CHUNK_PACKETS = 7
        private const val TS_SIZE = 188
        private const val PTS_DELAY_90K = 4500L          // PCR leads PTS by 50 ms
        private const val PSI_INTERVAL_US = 100_000L

        private val AAC_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000
        )

        private val CRC_TABLE = IntArray(256).also { t ->
            for (i in 0 until 256) {
                var c = i shl 24
                repeat(8) { c = if (c and 0x80000000.toInt() != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
                t[i] = c
            }
        }

        fun crc32Mpeg(data: ByteArray, off: Int, len: Int): Int {
            var crc = -1
            for (i in off until off + len) {
                crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF]
            }
            return crc
        }

        private val AUD_H264 = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())
        private val AUD_HEVC = byteArrayOf(0, 0, 0, 1, 0x46, 0x01, 0x50)
    }

    private val chunk = ByteArray(TS_SIZE * CHUNK_PACKETS)
    private var chunkLen = 0
    private val cc = IntArray(0x2000)
    private var lastPsiUs = Long.MIN_VALUE
    private val adtsFreqIdx = AAC_RATES.indexOf(audioSampleRate).let { if (it < 0) 3 else it }

    /** True for the first chunk of a key frame (PSI + IDR): the only safe place to resume after dropping data. */
    @Volatile var keyStart = false
    @Synchronized
    fun writeVideo(frame: ByteArray, ptsUs: Long, keyFrame: Boolean, config: ByteArray?) {
        if (keyFrame) keyStart = true
        if (keyFrame || ptsUs - lastPsiUs >= PSI_INTERVAL_US) writePsi(ptsUs)
        val aud = if (hevc) AUD_HEVC else AUD_H264
        val cfgLen = if (keyFrame && config != null) config.size else 0
        val payloadLen = aud.size + cfgLen + frame.size
        val pes = ByteArray(14 + payloadLen)
        val ts90 = ptsUs * 9 / 100
        pes[0] = 0; pes[1] = 0; pes[2] = 1; pes[3] = 0xE0.toByte()
        pes[4] = 0; pes[5] = 0                       // unbounded PES length (video)
        pes[6] = 0x84.toByte(); pes[7] = 0x80.toByte(); pes[8] = 5
        putTimestamp(pes, 9, 2, ts90 + PTS_DELAY_90K)
        var p = 14
        System.arraycopy(aud, 0, pes, p, aud.size); p += aud.size
        if (cfgLen > 0) { System.arraycopy(config!!, 0, pes, p, cfgLen); p += cfgLen }
        System.arraycopy(frame, 0, pes, p, frame.size)
        writePes(PID_VIDEO, pes, ts90, keyFrame)
        flush()
    }

    @Synchronized
    fun writeAudio(aac: ByteArray, ptsUs: Long) {
        if (!hasAudio) return
        val adtsLen = aac.size + 7
        val pesPayload = adtsLen
        val pes = ByteArray(14 + pesPayload)
        val ts90 = ptsUs * 9 / 100
        pes[0] = 0; pes[1] = 0; pes[2] = 1; pes[3] = 0xC0.toByte()
        val pesLen = 8 + pesPayload
        pes[4] = (pesLen shr 8).toByte(); pes[5] = pesLen.toByte()
        pes[6] = 0x84.toByte(); pes[7] = 0x80.toByte(); pes[8] = 5
        putTimestamp(pes, 9, 2, ts90 + PTS_DELAY_90K)
        // ADTS header (AAC-LC)
        pes[14] = 0xFF.toByte()
        pes[15] = 0xF1.toByte()
        pes[16] = ((1 shl 6) or (adtsFreqIdx shl 2) or (audioChannels shr 2)).toByte()
        pes[17] = (((audioChannels and 3) shl 6) or (adtsLen shr 11)).toByte()
        pes[18] = ((adtsLen shr 3) and 0xFF).toByte()
        pes[19] = (((adtsLen and 7) shl 5) or 0x1F).toByte()
        pes[20] = 0xFC.toByte()
        System.arraycopy(aac, 0, pes, 21, aac.size)
        writePes(PID_AUDIO, pes, null, false)
        flush()
    }

    // ------------------------------------------------------------------ internals

    private fun putTimestamp(b: ByteArray, pos: Int, marker: Int, ts: Long) {
        b[pos] = ((marker shl 4) or (((ts shr 30) and 7).toInt() shl 1) or 1).toByte()
        b[pos + 1] = ((ts shr 22) and 0xFF).toByte()
        b[pos + 2] = ((((ts shr 15) and 0x7F).toInt() shl 1) or 1).toByte()
        b[pos + 3] = ((ts shr 7) and 0xFF).toByte()
        b[pos + 4] = ((((ts) and 0x7F).toInt() shl 1) or 1).toByte()
    }

    private fun writePsi(ptsUs: Long) {
        lastPsiUs = ptsUs
        // PAT
        val pat = ByteArray(16)
        pat[0] = 0x00
        pat[1] = 0xB0.toByte(); pat[2] = 13
        pat[3] = 0; pat[4] = 1
        pat[5] = 0xC1.toByte(); pat[6] = 0; pat[7] = 0
        pat[8] = 0; pat[9] = 1
        pat[10] = (0xE0 or (PID_PMT shr 8)).toByte(); pat[11] = PID_PMT.toByte()
        putCrc(pat, 12, 12)
        writePsiPacket(0, pat)

        // PMT
        val vDesc = if (hevc) byteArrayOf(0x05, 0x04, 'H'.code.toByte(), 'E'.code.toByte(), 'V'.code.toByte(), 'C'.code.toByte()) else ByteArray(0)
        val streams = 5 + vDesc.size + (if (hasAudio) 5 else 0)
        val secLen = 9 + streams + 4
        val pmt = ByteArray(3 + secLen)
        pmt[0] = 0x02
        pmt[1] = (0xB0 or (secLen shr 8)).toByte(); pmt[2] = secLen.toByte()
        pmt[3] = 0; pmt[4] = 1
        pmt[5] = 0xC1.toByte(); pmt[6] = 0; pmt[7] = 0
        pmt[8] = (0xE0 or (PID_VIDEO shr 8)).toByte(); pmt[9] = PID_VIDEO.toByte()
        pmt[10] = 0xF0.toByte(); pmt[11] = 0
        var p = 12
        pmt[p++] = (if (hevc) 0x24 else 0x1B).toByte()
        pmt[p++] = (0xE0 or (PID_VIDEO shr 8)).toByte(); pmt[p++] = PID_VIDEO.toByte()
        pmt[p++] = (0xF0 or (vDesc.size shr 8)).toByte(); pmt[p++] = vDesc.size.toByte()
        System.arraycopy(vDesc, 0, pmt, p, vDesc.size); p += vDesc.size
        if (hasAudio) {
            pmt[p++] = 0x0F
            pmt[p++] = (0xE0 or (PID_AUDIO shr 8)).toByte(); pmt[p++] = PID_AUDIO.toByte()
            pmt[p++] = 0xF0.toByte(); pmt[p++] = 0
        }
        putCrc(pmt, p, p)
        writePsiPacket(PID_PMT, pmt)
    }

    private fun putCrc(b: ByteArray, pos: Int, len: Int) {
        val crc = crc32Mpeg(b, 0, len)
        b[pos] = (crc ushr 24).toByte(); b[pos + 1] = (crc ushr 16).toByte()
        b[pos + 2] = (crc ushr 8).toByte(); b[pos + 3] = crc.toByte()
    }

    private fun writePsiPacket(pid: Int, section: ByteArray) {
        val pkt = ByteArray(TS_SIZE) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or (pid shr 8)).toByte()
        pkt[2] = pid.toByte()
        pkt[3] = (0x10 or (cc[pid]++ and 0x0F)).toByte()
        pkt[4] = 0
        System.arraycopy(section, 0, pkt, 5, section.size)
        emit(pkt)
    }

    private fun writePes(pid: Int, pes: ByteArray, pcr90: Long?, randomAccess: Boolean) {
        var off = 0
        var first = true
        while (off < pes.size) {
            val pkt = ByteArray(TS_SIZE)
            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            pkt[2] = pid.toByte()
            val withPcr = first && pcr90 != null
            val capacity = if (withPcr) TS_SIZE - 4 - 8 else TS_SIZE - 4
            val remaining = pes.size - off
            val n = minOf(capacity, remaining)
            val stuff = capacity - n
            val afc: Int
            var pos = 4
            if (withPcr) {
                afc = 3
                pkt[pos++] = (7 + stuff).toByte()
                pkt[pos++] = (0x10 or (if (randomAccess) 0x40 else 0)).toByte()
                val base = pcr90!!
                pkt[pos++] = (base shr 25).toByte()
                pkt[pos++] = (base shr 17).toByte()
                pkt[pos++] = (base shr 9).toByte()
                pkt[pos++] = (base shr 1).toByte()
                pkt[pos++] = (((base and 1).toInt() shl 7) or 0x7E).toByte()
                pkt[pos++] = 0
                repeat(stuff) { pkt[pos++] = 0xFF.toByte() }
            } else if (stuff > 0) {
                afc = 3
                pkt[pos++] = (stuff - 1).toByte()
                if (stuff > 1) {
                    pkt[pos++] = 0
                    repeat(stuff - 2) { pkt[pos++] = 0xFF.toByte() }
                }
            } else {
                afc = 1
            }
            pkt[3] = ((afc shl 4) or (cc[pid]++ and 0x0F)).toByte()
            System.arraycopy(pes, off, pkt, pos, n)
            off += n
            first = false
            emit(pkt)
        }
    }

    private fun emit(pkt: ByteArray) {
        System.arraycopy(pkt, 0, chunk, chunkLen, TS_SIZE)
        chunkLen += TS_SIZE
        if (chunkLen == chunk.size) flush()
    }

    private fun flush() {
        if (chunkLen > 0) {
            sink(chunk, chunkLen)
            chunkLen = 0
        }
    }
}
