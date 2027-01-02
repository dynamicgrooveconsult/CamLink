package com.camlink

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Shared state between the video file player and the audio encoder (the file's sound replaces the microphone). */
object FileMedia {
    const val ID = "file:"
    /** True while the "pre-recorded video" source is the selected camera: the audio encoder then takes its sound from the file. */
    @Volatile var active = false
    /** Time (elapsedRealtime, ns) at which file position 0 is shown. Video frames and audio chunks are both stamped from it. */
    @Volatile var startNs = 0L
    @Volatile var gen = 0
    @Volatile var hasAudio = true
    /** True while the video is waiting: it shows its first picture (silent) and nothing plays until play() is called. */
    @Volatile var hold = true
    /** Starts the video from its very beginning, now. */
    fun play() { if (!hold) return; startNs = nowNs() + 300_000_000L; gen++; q.clear(); hold = false }
    class Chunk(val ptsUs: Long, val data: ByteArray)
    val q = LinkedBlockingQueue<Chunk>(48)
    fun nowNs() = SystemClock.elapsedRealtimeNanos()
}

/**
 * Plays a video file into the same GPU stage a camera feeds, so it is streamed / recorded exactly like a live camera
 * (all destinations, overlays, zoom). Picture and sound run on one clock, frame by frame, so they stay in sync.
 */
class FileSource(private val ctx: Context) {
    @Volatile private var stopFlag = true
    private var threads = ArrayList<Thread>()
    @Volatile var rotation = 0
    @Volatile var durationUs = 0L

    fun start(uri: Uri, loop: Boolean, surface: Surface, ready: (Int, Int) -> Unit, fail: (String) -> Unit, ended: () -> Unit) {
        stop()
        stopFlag = false
        FileMedia.q.clear()
        val probe = MediaExtractor()
        var vIdx = -1; var aIdx = -1
        var vFmt: MediaFormat? = null; var aFmt: MediaFormat? = null
        try {
            probe.setDataSource(ctx, uri, null)
            for (i in 0 until probe.trackCount) {
                val f = probe.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/") && vIdx < 0) { vIdx = i; vFmt = f }
                else if (m.startsWith("audio/") && aIdx < 0) { aIdx = i; aFmt = f }
            }
        } catch (e: Exception) { try { probe.release() } catch (_: Exception) {}; fail("Cannot open the video file: ${e.message}"); return }
        try { probe.release() } catch (_: Exception) {}
        if (vFmt == null) { fail("This file has no picture"); return }
        val w = vFmt.getInteger(MediaFormat.KEY_WIDTH); val h = vFmt.getInteger(MediaFormat.KEY_HEIGHT)
        rotation = if (vFmt.containsKey(MediaFormat.KEY_ROTATION)) vFmt.getInteger(MediaFormat.KEY_ROTATION) else 0
        durationUs = if (vFmt.containsKey(MediaFormat.KEY_DURATION)) vFmt.getLong(MediaFormat.KEY_DURATION) else 0L
        FileMedia.hasAudio = aFmt != null
        FileMedia.hold = true
        FileMedia.gen++
        FileMedia.startNs = FileMedia.nowNs() + 300_000_000L           // a short run-up so audio and video begin together
        val t0 = FileMedia.startNs
        ready(w, h)
        val vt = Thread({ playVideo(uri, vIdx, vFmt, surface, loop, fail, ended) }, "file-video")
        threads.add(vt); vt.start()
        if (aFmt != null) { val at = Thread({ playAudio(uri, aIdx, aFmt, loop) }, "file-audio"); threads.add(at); at.start() }
    }

    fun stop() {
        stopFlag = true
        for (t in threads) { try { t.interrupt() } catch (_: Exception) {} }
        for (t in threads) { try { t.join(1500) } catch (_: Exception) {} }
        threads.clear()
        FileMedia.q.clear()
    }

    private fun sleepUntil(ns: Long) {
        while (!stopFlag) {
            val d = ns - FileMedia.nowNs()
            if (d <= 0) return
            try { Thread.sleep(minOf(d / 1_000_000L, 50L).coerceAtLeast(1L)) } catch (_: InterruptedException) { return }
        }
    }

    private fun playVideo(uri: Uri, idx: Int, fmt: MediaFormat, surface: Surface, loop: Boolean, fail: (String) -> Unit, ended: () -> Unit) {
        var ex: MediaExtractor? = null
        var dec: MediaCodec? = null
        try {
            ex = MediaExtractor().also { it.setDataSource(ctx, uri, null); it.selectTrack(idx) }
            dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            dec.configure(fmt, surface, null, 0)
            dec.start()
            val info = MediaCodec.BufferInfo()
            var eosIn = false
            var offsetUs = 0L
            var lastPts = 0L
            var done = false
            // Waiting: show the first picture again and again (so the stream and the preview stay alive) until play() is called.
            while (!stopFlag && FileMedia.hold) {
                try {
                    ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); dec.flush()
                    val i = dec.dequeueInputBuffer(20_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n >= 0) {
                            dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            val i2 = dec.dequeueInputBuffer(20_000)
                            if (i2 >= 0) dec.queueInputBuffer(i2, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            val until = SystemClock.uptimeMillis() + 400
                            while (SystemClock.uptimeMillis() < until) {
                                val o = dec.dequeueOutputBuffer(info, 20_000)
                                if (o >= 0) {
                                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                    if (info.size > 0) dec.releaseOutputBuffer(o, FileMedia.nowNs()) else dec.releaseOutputBuffer(o, false)
                                    if (eos || info.size > 0) break
                                }
                            }
                        }
                    }
                } catch (e: Exception) { Diag.log("Video file hold: $e") }
                try { Thread.sleep(70) } catch (_: InterruptedException) { break }
            }
            if (stopFlag) return
            ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); dec.flush()
            val t0 = FileMedia.startNs
            while (!stopFlag && !done) {
                if (!eosIn) {
                    val i = dec.dequeueInputBuffer(8_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n < 0) { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eosIn = true }
                        else { dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 8_000)
                if (o >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        dec.releaseOutputBuffer(o, false)
                        if (loop) {
                            offsetUs += if (durationUs > 0) durationUs else lastPts + 33_000
                            ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC); dec.flush(); eosIn = false; lastPts = 0
                        } else done = true
                        continue
                    }
                    lastPts = maxOf(lastPts, info.presentationTimeUs)
                    val due = t0 + (info.presentationTimeUs + offsetUs) * 1000L
                    val late = FileMedia.nowNs() - due
                    if (late > 200_000_000L) dec.releaseOutputBuffer(o, false)            // far behind: skip this picture
                    else {
                        sleepUntil(due - 20_000_000L)
                        if (stopFlag) { dec.releaseOutputBuffer(o, false); break }
                        dec.releaseOutputBuffer(o, maxOf(due, FileMedia.nowNs()))              // the picture is stamped with its own time
                    }
                }
            }
            if (!stopFlag && done) { sleepUntil(FileMedia.nowNs() + 400_000_000L); if (!stopFlag) ended() }
        } catch (e: Exception) {
            if (!stopFlag) { Diag.log("Video file: $e"); fail("Video file problem: ${e.message}") }
        } finally {
            try { dec?.stop() } catch (_: Exception) {}
            try { dec?.release() } catch (_: Exception) {}
            try { ex?.release() } catch (_: Exception) {}
        }
    }

    private fun playAudio(uri: Uri, idx: Int, fmt: MediaFormat, loop: Boolean) {
        var ex: MediaExtractor? = null
        var dec: MediaCodec? = null
        try {
            ex = MediaExtractor().also { it.setDataSource(ctx, uri, null); it.selectTrack(idx) }
            dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            dec.configure(fmt, null, null, 0)
            dec.start()
            val info = MediaCodec.BufferInfo()
            var sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var eosIn = false
            var offsetUs = 0L
            var lastPts = 0L
            var pos = 0.0                      // read position of the resampler, in input frames
            var pl = 0; var pr = 0             // last input frame of the previous buffer
            val dur = durationUs
            while (!stopFlag && FileMedia.hold) { try { Thread.sleep(20) } catch (_: InterruptedException) { break } }     // silent until the video is released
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
                    val nf = dec.outputFormat
                    sr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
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
                            val l = (aL + (bL - aL) * fr).toInt().coerceIn(-32768, 32767)
                            val r = (aR + (bR - aR) * fr).toInt().coerceIn(-32768, 32767)
                            out.write(l and 0xFF); out.write((l shr 8) and 0xFF); out.write(r and 0xFF); out.write((r shr 8) and 0xFF)
                            p += step
                        }
                        pos = p - n
                        if (n > 0) { pl = s(n - 1, 0); pr = s(n - 1, 1) }
                        val bytes = out.toByteArray()
                        var off = 0
                        val basePts = info.presentationTimeUs + offsetUs
                        while (off < bytes.size && !stopFlag) {
                            val len = minOf(4096, bytes.size - off)
                            val c = FileMedia.Chunk(basePts + off / 4L * 1_000_000L / 48000L, bytes.copyOfRange(off, off + len))
                            while (!stopFlag && !FileMedia.q.offer(c, 100, TimeUnit.MILLISECONDS)) { }       // waits here: the decoder never runs far ahead
                            off += len
                        }
                    }
                    lastPts = maxOf(lastPts, info.presentationTimeUs)
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    dec.releaseOutputBuffer(o, false)
                    if (eos) {
                        if (loop) { offsetUs += if (dur > 0) dur else lastPts; ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC); dec.flush(); eosIn = false; lastPts = 0 }
                        else break
                    }
                }
            }
        } catch (e: Exception) {
            if (!stopFlag) Diag.log("Video file audio: $e")
        } finally {
            try { dec?.stop() } catch (_: Exception) {}
            try { dec?.release() } catch (_: Exception) {}
            try { ex?.release() } catch (_: Exception) {}
        }
    }
}
