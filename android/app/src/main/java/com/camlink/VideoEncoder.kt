package com.camlink

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface

/** Hardware H.264 / HEVC encoder fed by a Surface (Camera2 renders straight into it). */
class VideoEncoder(
    private val cfg: StreamConfig,
    private val startClockUs: Long,
    private val onFrame: (data: ByteArray, ptsUs: Long, key: Boolean, config: ByteArray?) -> Unit,
) {
    private var codec: MediaCodec? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var config: ByteArray? = null
    private var anchorCamUs = -1L
    private var anchorClockUs = 0L
    /** Offset that turns camera timestamps into Clock time, or MIN_VALUE when the camera clock is unknown (then the first output is the anchor). */
    private var camToClockUs = Long.MIN_VALUE
    @Volatile var framesOut = 0L
    /** Set once the encoder reports its real output format (needed to write MP4 files). */
    @Volatile var outputFormat: MediaFormat? = null
    @Volatile var currentBitrate = cfg.bitrateKbps * 1000

    lateinit var inputSurface: Surface
        private set

    fun start() {
        val mime = if (cfg.hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val fmt = MediaFormat.createVideoFormat(mime, cfg.width, cfg.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_PRIORITY, 0)               // real-time
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(cfg.fps, 30))
            setInteger(MediaFormat.KEY_PROFILE,
                if (cfg.hevc) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                else MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
        }
        // Pick an encoder. findEncoderForFormat is strict (profile / latency / CBR keys), and many phones
        // refuse the strict format although they encode 1080p/4K fine, so fall back to looser lookups.
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val loose = MediaFormat.createVideoFormat(mime, cfg.width, cfg.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrateKbps * 1000)
        }
        val name = list.findEncoderForFormat(fmt)
            ?: list.findEncoderForFormat(loose)
            ?: list.codecInfos.filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
                .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
                .firstOrNull()?.name
            ?: throw IllegalStateException(
                "This phone has no ${if (cfg.hevc) "HEVC" else "H.264"} encoder. " +
                    "Try the other codec (HEVC / H.264) in the app."
            )
        var c = MediaCodec.createByCodecName(name)
        try {
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            // Some encoders reject optional keys (profile / latency / CBR). Retry with the essentials only.
            Log.w("CamLink", "Encoder rejected full format (${e.message}); retrying minimal")
            try { c.release() } catch (_: Exception) {}
            c = MediaCodec.createByCodecName(name)
            val minimal = MediaFormat.createVideoFormat(mime, cfg.width, cfg.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrateKbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            c.configure(minimal, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        inputSurface = c.createInputSurface()
        c.start()
        codec = c
        running = true
        thread = Thread({ drain(c) }, "video-enc-drain").also { it.start() }
        Log.i("CamLink", "Video encoder: $name")
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try { c.dequeueOutputBuffer(info, 100_000) } catch (e: Exception) { break }
            when {
                idx >= 0 -> {
                    val buf = c.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        val arr = ByteArray(info.size)
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        buf.get(arr)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            config = arr
                        } else {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            if (anchorCamUs < 0) {
                                anchorCamUs = info.presentationTimeUs; anchorClockUs = Clock.nowUs()
                                // Camera frames carry the moment they were captured. If that clock is the phone's own clock, use it as it is: anchoring
                                // on the first encoded frame would add the encoder's start-up delay (often 0.1-0.3 s) and make the picture late.
                                val offMono = (android.os.SystemClock.elapsedRealtimeNanos() - System.nanoTime()) / 1000
                                val dSame = anchorClockUs - info.presentationTimeUs
                                val dMono = anchorClockUs - (info.presentationTimeUs + offMono)
                                camToClockUs = when { dSame in 0..2_000_000 -> 0L; dMono in 0..2_000_000 -> offMono; else -> Long.MIN_VALUE }
                                Diag.log("Video clock: " + (if (camToClockUs == Long.MIN_VALUE) "unknown, anchored on the first frame" else "camera time used directly") + " (first frame ${(if (dSame in 0..2_000_000) dSame else dMono) / 1000} ms old)")
                            }
                            val pts = maxOf(0L, if (camToClockUs != Long.MIN_VALUE) info.presentationTimeUs + camToClockUs - startClockUs
                                      else anchorClockUs + (info.presentationTimeUs - anchorCamUs) - startClockUs)
                            framesOut++
                            onFrame(arr, pts, key, config)
                        }
                    }
                    try { c.releaseOutputBuffer(idx, false) } catch (_: Exception) {}
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outputFormat = try { c.outputFormat } catch (_: Exception) { null }
                else -> {}
            }
        }
    }

    fun setBitrate(bps: Int) {
        currentBitrate = bps
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
        } catch (_: Exception) {}
    }

    fun requestKeyFrame() {
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {}
    }

    fun stop() {
        running = false
        try { thread?.join(500) } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
    }
}
