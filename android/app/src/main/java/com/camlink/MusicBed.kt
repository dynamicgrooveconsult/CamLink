package com.camlink

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Waiting-screen music. Plays while the flyer / motion background is showing and stops the moment it is hidden.
 * Before the live starts it plays on the phone's speaker; once streaming or recording it goes out with the stream
 * (instead of the microphone) so the audience hears it too.
 */
object MusicBed {
    private var ctx: Context? = null
    @Volatile private var wanted = false
    @Volatile private var encoderOn = false
    private var local: MediaPlayer? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var stopFlag = false
    private val q = LinkedBlockingQueue<ByteArray>(24)
    private var left: ByteArray? = null
    private var leftPos = 0

    fun file(c: Context) = File(c.filesDir, "flyer_music.dat")
    fun has(c: Context) = file(c).exists()
    fun init(c: Context) { ctx = c.applicationContext }

    fun save(c: Context, open: () -> java.io.InputStream?): Boolean {
        val tmp = File(c.filesDir, "flyer_music.tmp")
        open()?.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } } ?: return false
        val f = file(c); f.delete()
        return tmp.renameTo(f)
    }
    fun clear(c: Context) { setWanted(false); file(c).delete() }

    /** Called when the flyer is shown (true) or hidden (false). */
    @Synchronized fun setWanted(on: Boolean) { wanted = on; update() }
    /** Called by the audio encoder when the live / recording audio starts or stops. */
    @Synchronized fun encoder(on: Boolean) { encoderOn = on; update() }
    fun streaming() = thread != null

    @Synchronized private fun update() {
        val c = ctx
        val ok = c != null && wanted && has(c)
        val toStream = ok && encoderOn && !FileMedia.active
        val toLocal = ok && !encoderOn
        // phone speaker (before going live)
        if (toLocal && local == null) {
            try {
                val mp = MediaPlayer(); local = mp
                mp.setDataSource(file(c!!).path); mp.isLooping = true
                mp.setOnPreparedListener { try { it.start() } catch (_: Exception) {} }
                mp.setOnErrorListener { _, _, _ -> true }
                mp.prepareAsync()
            } catch (e: Exception) { Diag.log("Music: $e"); try { local?.release() } catch (_: Exception) {}; local = null }
        } else if (!toLocal && local != null) {
            try { local?.stop() } catch (_: Exception) {}
            try { local?.release() } catch (_: Exception) {}
            local = null
        }
        // into the stream
        if (toStream && thread == null) {
            stopFlag = false; q.clear(); left = null; leftPos = 0
            val t = Thread({ decode(file(c!!).path) }, "music-bed"); thread = t; t.start()
        } else if (!toStream && thread != null) {
            stopFlag = true
            try { thread?.interrupt() } catch (_: Exception) {}
            thread = null; q.clear(); left = null
        }
    }

    /** Replaces [n] bytes of 48 kHz stereo audio with the music. Returns false when the music is not going into the stream. */
    fun fill(buf: ByteArray, n: Int): Boolean {
        if (thread == null) return false
        var o = 0
        while (o < n) {
            var l = left
            if (l == null || leftPos >= l.size) { l = q.poll(); left = l; leftPos = 0 }
            if (l == null) { java.util.Arrays.fill(buf, o, n, 0); break }        // music not ready yet: silence, never the microphone
            val k = minOf(n - o, l.size - leftPos)
            System.arraycopy(l, leftPos, buf, o, k); leftPos += k; o += k
        }
        return true
    }

    private fun decode(path: String) {
        var ex: MediaExtractor? = null
        var dec: MediaCodec? = null
        try {
            ex = MediaExtractor(); ex.setDataSource(path)
            var idx = -1; var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) { val f = ex.getTrackFormat(i); if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { idx = i; fmt = f; break } }
            if (idx < 0 || fmt == null) { Diag.log("Music: no sound in that file"); return }
            ex.selectTrack(idx)
            dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            dec.configure(fmt, null, null, 0); dec.start()
            var sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            val info = MediaCodec.BufferInfo()
            var eosIn = false
            var pos = 0.0; var pl = 0; var pr = 0
            while (!stopFlag) {
                if (!eosIn) {
                    val i = dec.dequeueInputBuffer(8_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n < 0) { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eosIn = true }
                        else { dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 8_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = dec.outputFormat; sr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (o >= 0) {
                    if (info.size > 0 && ch >= 1) {
                        val bb = dec.getOutputBuffer(o)!!.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        bb.position(info.offset); bb.limit(info.offset + info.size)
                        val sb = bb.asShortBuffer()
                        val n = sb.remaining() / ch
                        val step = sr / 48000.0
                        val out = java.io.ByteArrayOutputStream(n * 4 * 48000 / maxOf(sr, 1) + 64)
                        var p = pos
                        fun s(i: Int, c: Int): Int = sb.get(i * ch + minOf(c, ch - 1)).toInt()
                        while (p < n - 1) {
                            val i0 = Math.floor(p).toInt(); val fr = p - i0
                            val aL = if (i0 < 0) pl else s(i0, 0); val aR = if (i0 < 0) pr else s(i0, 1)
                            val bL = s(i0 + 1, 0); val bR = s(i0 + 1, 1)
                            val l = (aL + (bL - aL) * fr).toInt().coerceIn(-32768, 32767); val r = (aR + (bR - aR) * fr).toInt().coerceIn(-32768, 32767)
                            out.write(l and 0xFF); out.write((l shr 8) and 0xFF); out.write(r and 0xFF); out.write((r shr 8) and 0xFF)
                            p += step
                        }
                        pos = p - n
                        if (n > 0) { pl = s(n - 1, 0); pr = s(n - 1, 1) }
                        val bytes = out.toByteArray()
                        if (bytes.isNotEmpty()) { while (!stopFlag && !q.offer(bytes, 100, TimeUnit.MILLISECONDS)) { } }    // waits: the stream drains it in real time
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    dec.releaseOutputBuffer(o, false)
                    if (eos) { ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC); dec.flush(); eosIn = false }      // music loops until the flyer is hidden
                }
            }
        } catch (e: Exception) {
            if (!stopFlag) Diag.log("Music: $e")
        } finally {
            try { dec?.stop() } catch (_: Exception) {}
            try { dec?.release() } catch (_: Exception) {}
            try { ex?.release() } catch (_: Exception) {}
        }
    }
}
