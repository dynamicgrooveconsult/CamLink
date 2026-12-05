package com.camlink

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder

/** Microphone -> AAC-LC. Timestamps come from the sample counter, so audio is perfectly regular. */
class AudioEncoder(
    private val bitrateKbps: Int,
    private val startClockUs: Long,
    private val ctx: android.content.Context? = null,
    private val deviceId: Int = 0,
    private val onFrame: (aac: ByteArray, ptsUs: Long) -> Unit,
) {
    companion object { const val RATE = 48000; const val CHANNELS = 2 }

    private var rec: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var inThread: Thread? = null
    private var outThread: Thread? = null
    @Volatile private var running = false
    @Volatile var muted = false
    /** Linear microphone gain applied before encoding (1.0 = unchanged). */
    @Volatile var gain = 1.0f
    /** Peak level of the last block, 0..1 (for the meter). */
    @Volatile var level = 0f
    @Volatile var outputFormat: MediaFormat? = null

    @SuppressLint("MissingPermission")
    fun start() {
        val minBuf = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val am = ctx?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
        val dev = if (deviceId != 0) am?.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)?.firstOrNull { it.id == deviceId } else null
        // External mic (USB / wired / Bluetooth): use the plain MIC source so Android does not override the chosen input.
        val src = if (dev != null) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.CAMCORDER
        val r = AudioRecord(
            src, RATE, AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, 16384))
        if (dev != null) {
            try {
                if (dev.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    if (android.os.Build.VERSION.SDK_INT >= 31) am?.setCommunicationDevice(dev)
                    else @Suppress("DEPRECATION") am?.startBluetoothSco()
                }
                r.preferredDevice = dev
            } catch (e: Exception) { Diag.log("audio device: ${e.message}") }
        }
        rec = r
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        codec = c
        running = true
        r.startRecording()
        inThread = Thread({ feed(r, c) }, "audio-in").also { it.start() }
        outThread = Thread({ drain(c) }, "audio-out").also { it.start() }
    }

    private fun feed(r: AudioRecord, c: MediaCodec) {
        val tmp = ByteArray(4096)
        var samples = 0L
        var anchor = -1L
        while (running) {
            val n = r.read(tmp, 0, tmp.size)
            if (n <= 0) continue
            if (anchor < 0) anchor = Clock.nowUs() - (n / (2 * CHANNELS)) * 1_000_000L / RATE
            if (muted) java.util.Arrays.fill(tmp, 0, n, 0)
            else processBlock(tmp, n)
            val idx = try { c.dequeueInputBuffer(20_000) } catch (e: Exception) { break }
            if (idx < 0) continue
            val buf = c.getInputBuffer(idx) ?: continue
            buf.clear(); buf.put(tmp, 0, n)
            val ptsUs = anchor + samples * 1_000_000L / RATE
            c.queueInputBuffer(idx, 0, n, ptsUs, 0)
            samples += n / (2 * CHANNELS)
        }
    }

    /** Apply gain (with clipping) and measure the peak, on 16-bit little-endian PCM. */
    private fun processBlock(b: ByteArray, n: Int) {
        val g = gain
        var peak = 0
        var i = 0
        while (i + 1 < n) {
            var s = (b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)     // sign-extended 16-bit
            if (g != 1.0f) {
                s = (s * g).toInt().coerceIn(-32768, 32767)
                b[i] = (s and 0xFF).toByte(); b[i + 1] = ((s shr 8) and 0xFF).toByte()
            }
            val m = if (s < 0) -s else s
            if (m > peak) peak = m
            i += 2
        }
        level = peak / 32768f
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try { c.dequeueOutputBuffer(info, 100_000) } catch (e: Exception) { break }
            if (idx >= 0) {
                val buf = c.getOutputBuffer(idx)
                if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val arr = ByteArray(info.size)
                    buf.position(info.offset); buf.limit(info.offset + info.size)
                    buf.get(arr)
                    onFrame(arr, info.presentationTimeUs - startClockUs)
                }
                try { c.releaseOutputBuffer(idx, false) } catch (_: Exception) {}
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outputFormat = try { c.outputFormat } catch (_: Exception) { null }
            }
        }
    }

    fun stop() {
        running = false
        try { inThread?.join(500); outThread?.join(500) } catch (_: Exception) {}
        try { rec?.stop(); rec?.release() } catch (_: Exception) {}
        try { codec?.stop(); codec?.release() } catch (_: Exception) {}
        try {
            val am = ctx?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
            if (android.os.Build.VERSION.SDK_INT >= 31) am?.clearCommunicationDevice()
            else @Suppress("DEPRECATION") am?.stopBluetoothSco()
        } catch (_: Exception) {}
        rec = null; codec = null; level = 0f
    }
}
