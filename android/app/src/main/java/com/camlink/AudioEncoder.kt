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
    /** Name of the input Android really uses (for the Audio tab). */
    @Volatile var routed = ""
    @Volatile private var muteUntilMs = 0L
    private var scoMode = false
    private var monoMode = false          // mic delivers mono (Bluetooth 16 kHz, or a USB mic that refused stereo): upsampled to the 48 kHz stereo we encode
    private var monoRate = 16000
    private var prevS = 0
    private val monoBuf = ShortArray(320)
    /** Plays exactly what is being sent/recorded into headphones (never the speaker). */
    @Volatile var monitor = false
    /** Shifts the audio timestamps: positive = audio plays later, negative = earlier (A/V sync trim). */
    @Volatile var userOffsetUs = 0L                       // the Audio delay slider (live)
    @Volatile private var compUs = 0L                     // automatic correction for a slow microphone path (Bluetooth)
    private val offsetUs: Long get() = userOffsetUs + compUs - AudioFx.latencyUs()
    @Volatile var outputFormat: MediaFormat? = null

    @SuppressLint("MissingPermission")
    fun start() {
        userOffsetUs = (ctx?.getSharedPreferences("camlink", android.content.Context.MODE_PRIVATE)?.getInt("audioDelay", 0) ?: 0) * 1000L
        ctx?.let { MusicBed.init(it) }
        if (FileMedia.active) { startFile(); MusicBed.encoder(true); return }
        val minBuf = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val am = ctx?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
        val dev = if (deviceId != 0) am?.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)?.firstOrNull { it.id == deviceId } else null
        // "Phone microphone" must really mean the phone's mic, even when a USB mic is plugged in (Android would otherwise pick the USB one).
        val builtin = if (dev == null) Monitor.builtinMic(ctx) else null
        // External mic (USB / wired / Bluetooth): use the plain MIC source so Android does not override the chosen input.
        scoMode = dev?.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        // A Bluetooth headset mic only works after its voice link is opened, and then only at 16 kHz mono.
        if (scoMode && dev != null) BtSco.start(ctx, dev)
        val src = if (scoMode) MediaRecorder.AudioSource.VOICE_COMMUNICATION else if (dev != null) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.CAMCORDER
        monoMode = scoMode; monoRate = 16000
        // A Bluetooth mic reaches the phone about 0.2 s after the sound was made, but Android stamps it as if it were instant: move it earlier.
        compUs = if (scoMode) -200_000L else 0L
        fun open(mono: Boolean, rate: Int, source: Int): AudioRecord {
            val ch = if (mono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            val m = AudioRecord.getMinBufferSize(rate, ch, AudioFormat.ENCODING_PCM_16BIT)
            return AudioRecord(source, rate, ch, AudioFormat.ENCODING_PCM_16BIT, maxOf(m * 2, if (mono) 8192 else 16384))
        }
        var r = if (scoMode) open(true, 16000, src) else open(false, RATE, src)
        if (!scoMode && r.state != AudioRecord.STATE_INITIALIZED) {       // some USB mics refuse stereo: try mono, then other sources
            Diag.log("Microphone refused stereo, trying mono")
            try { r.release() } catch (_: Exception) {}
            r = open(true, RATE, src); monoMode = true; monoRate = RATE
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                try { r.release() } catch (_: Exception) {}
                r = open(true, RATE, MediaRecorder.AudioSource.DEFAULT)
            }
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) Diag.log("Microphone could not be opened (state ${r.state})")
        if (dev != null) {
            try { r.preferredDevice = dev } catch (e: Exception) { Diag.log("audio device: ${e.message}") }
        }
        if (builtin != null) { try { r.preferredDevice = builtin } catch (e: Exception) { Diag.log("audio device: ${e.message}") } }
        rec = r
        muteUntilMs = System.currentTimeMillis() + 600          // hide the burst of static some USB / Bluetooth mics make while they start
        try {
            @Suppress("DEPRECATION")
            r.addOnRoutingChangedListener({ rr ->
                val d = rr.routedDevice
                routed = if (d != null) Monitor.label(d) else ""
                muteUntilMs = System.currentTimeMillis() + 700
                Diag.log("Microphone input is now: ${if (d != null) Monitor.label(d) else "unknown"} (${r.sampleRate} Hz, ${r.channelCount} ch)")
            }, null)
        } catch (_: Throwable) {}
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
        try { r.startRecording() } catch (e: Exception) { Diag.log("Microphone start failed: ${e.message}") }
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) Diag.log("Microphone is not recording (another app may be using it, or Android refused this input)")
        try { r.routedDevice?.let { routed = Monitor.label(it) } } catch (_: Exception) {}
        MusicBed.encoder(true)
        inThread = Thread({ feed(r, c) }, "audio-in").also { it.start() }
        outThread = Thread({ drain(c) }, "audio-out").also { it.start() }
    }

    /** Pre-recorded video: the sound comes from the file (already 48 kHz stereo), not the microphone. */
    private fun startFile() {
        routed = "video file"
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
        inThread = Thread({ feedFile(c) }, "audio-file").also { it.start() }
        outThread = Thread({ drain(c) }, "audio-out").also { it.start() }
    }

    private fun feedFile(c: MediaCodec) {
        val silence = ByteArray(4096)
        var gen = -1
        var nextUs = -1L                                    // file position right after the last audio we sent
        var lastSent = 0L
        fun emit(data: ByteArray, len: Int, filePtsUs: Long) {
            val b = if (data === silence) ByteArray(len) else data.copyOf(len)
            if (muted || !FileMedia.hasAudio && data !== silence) java.util.Arrays.fill(b, 0)
            else processBlock(b, len)
            if (monitor) mon.write(b, len) else mon.close()
            val idx = try { c.dequeueInputBuffer(20_000) } catch (e: Exception) { return }
            if (idx < 0) return
            val buf = c.getInputBuffer(idx) ?: return
            buf.clear(); buf.put(b, 0, len)
            var pts = maxOf(0L, FileMedia.startNs / 1000 + filePtsUs + offsetUs)
            if (pts <= lastSent) pts = lastSent + 1
            lastSent = pts
            c.queueInputBuffer(idx, 0, len, pts, 0)
        }
        while (running) {
            if (FileMedia.gen != gen) { gen = FileMedia.gen; nextUs = -1L }              // the video (re)started: begin again on its clock
            val nowUs = (FileMedia.nowNs() - FileMedia.startNs) / 1000
            if (nowUs < 0) { try { Thread.sleep(5) } catch (_: Exception) {}; continue }
            val ch = FileMedia.q.peek()
            if (ch != null && ch.ptsUs <= nowUs + 10_000) {
                FileMedia.q.poll()
                emit(ch.data, ch.data.size, ch.ptsUs)
                nextUs = ch.ptsUs + ch.data.size / 4L * 1_000_000L / RATE
                continue
            }
            if (nextUs < 0) nextUs = nowUs
            if (nowUs - nextUs > 30_000) {                    // nothing to play right now (no sound in the file, or a gap): send silence so the stream stays continuous
                val fr = minOf((nowUs - nextUs) * RATE / 1_000_000L, 1024L).toInt()
                emit(silence, fr * 4, nextUs)
                nextUs += fr * 1_000_000L / RATE
            } else try { Thread.sleep(4) } catch (_: Exception) {}
        }
    }

    private fun feed(r: AudioRecord, c: MediaCodec) {
        val tmp = ByteArray(4096)
        var samples = 0L
        var anchor = -1L
        // The microphone has its own delay before sound reaches us. Ask Android when each recorded sample was REALLY captured
        // and stamp the audio with that, so it lines up with the camera frames (which are stamped at capture too).
        val ts = android.media.AudioTimestamp()
        val rateIn = if (monoMode) monoRate else RATE
        var tsDone = false
        val tStart = System.currentTimeMillis()
        var inFrames = 0L                 // frames the microphone delivered so far (counted even when we had to drop some)
        var nextCheck = 0L
        var fixes = 0
        while (running) {
            val n = if (monoMode) {
                val m = r.read(monoBuf, 0, monoBuf.size)
                if (m <= 0) m else upsample(m, tmp)
            } else r.read(tmp, 0, tmp.size)
            if (n <= 0) { if (n < 0) { Diag.log("audio read error $n"); try { Thread.sleep(20) } catch (_: Exception) {} }; continue }
            if (anchor < 0) anchor = Clock.nowUs() - (n / (2 * CHANNELS)) * 1_000_000L / RATE
            val inCount = n / (2 * CHANNELS) / (if (monoMode) 48000 / monoRate else 1)
            if (!tsDone) {
                val ok = try { r.getTimestamp(ts, android.media.AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS && ts.framePosition > 0 } catch (_: Throwable) { false }
                if (ok) {
                    anchor = ts.nanoTime / 1000 - ts.framePosition * 1_000_000L / rateIn
                    tsDone = true
                    Diag.log("Audio clock: microphone delay accounted for")
                } else if (System.currentTimeMillis() - tStart < 500) {
                    samples += n / (2 * CHANNELS); inFrames += inCount             // not stamped yet: skip these first few milliseconds
                    continue
                } else { tsDone = true; Diag.log("Audio clock: this phone gives no capture time, using the read time") }
            }
            // Keep the sound locked to real time. Microphone clocks (Bluetooth and USB especially) run a little fast or slow, and
            // chunks can be lost; left alone that shows up as a slowly growing delay. Twice a second compare where this chunk SHOULD
            // be on the clock with where we put it, and fill the gap with silence (or drop a chunk) when they differ by over 40 ms.
            val nowMs = System.currentTimeMillis()
            if (nowMs >= nextCheck) {
                nextCheck = nowMs + 500
                val ok = try { r.getTimestamp(ts, android.media.AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS && ts.framePosition > 0 } catch (_: Throwable) { false }
                if (ok) {
                    val trueNext = ts.nanoTime / 1000 + (inFrames - ts.framePosition) * 1_000_000L / rateIn
                    val ours = anchor + samples * 1_000_000L / RATE
                    val diff = trueNext - ours
                    if (diff > 40_000) {
                        var pad = minOf(diff, 1_000_000L) * RATE / 1_000_000L           // frames of silence
                        val z = ByteArray(4096)
                        while (pad > 0) {
                            val fr = minOf(pad, (z.size / (2 * CHANNELS)).toLong()).toInt()
                            val pi = try { c.dequeueInputBuffer(20_000) } catch (e: Exception) { -1 }
                            if (pi < 0) break
                            val pb = c.getInputBuffer(pi) ?: break
                            pb.clear(); pb.put(z, 0, fr * 2 * CHANNELS)
                            c.queueInputBuffer(pi, 0, fr * 2 * CHANNELS, maxOf(0L, anchor + samples * 1_000_000L / RATE + offsetUs), 0)
                            samples += fr; pad -= fr
                        }
                        if (++fixes <= 5) Diag.log("Audio kept in time: filled ${diff / 1000} ms that the microphone did not deliver")
                    } else if (diff < -40_000) {
                        inFrames += inCount
                        if (++fixes <= 5) Diag.log("Audio kept in time: dropped a chunk (${-diff / 1000} ms ahead)")
                        continue
                    }
                }
            }
            inFrames += inCount
            val bed = MusicBed.fill(tmp, n)                     // waiting-screen music replaces the microphone while it plays
            if (muted || (!bed && System.currentTimeMillis() < muteUntilMs)) java.util.Arrays.fill(tmp, 0, n, 0)
            else { if (!bed) AudioFx.process(tmp, n); processBlock(tmp, n) }
            if (monitor) mon.write(tmp, n) else mon.close()
            val idx = try { c.dequeueInputBuffer(20_000) } catch (e: Exception) { break }
            if (idx < 0) continue
            val buf = c.getInputBuffer(idx) ?: continue
            buf.clear(); buf.put(tmp, 0, n)
            val ptsUs = maxOf(0L, anchor + samples * 1_000_000L / RATE + offsetUs)
            c.queueInputBuffer(idx, 0, n, ptsUs, 0)
            samples += n / (2 * CHANNELS)
        }
    }

    private val mon = MonitorOut(ctx)
    private fun closeMon() = mon.close()

    /** 16 kHz mono (Bluetooth) -> 48 kHz stereo, with a straight-line fill between samples. Returns bytes written. */
    private fun upsample(cnt: Int, out: ByteArray): Int {
        var o = 0
        for (i in 0 until cnt) {
            val cur = monoBuf[i].toInt()
            val f = 48000 / monoRate
            for (k in 1..f) {
                val v = prevS + (cur - prevS) * k / f
                val lo = (v and 0xFF).toByte(); val hi = ((v shr 8) and 0xFF).toByte()
                out[o] = lo; out[o + 1] = hi; out[o + 2] = lo; out[o + 3] = hi; o += 4
            }
            prevS = cur
        }
        return o
    }

    private var lim = 1f                                    // limiter gain (1 = no reduction)

    /** Apply gain, then a fast peak limiter so loud USB / external mics are tamed instead of hard-clipping. Level = peak before limiting. */
    private fun processBlock(b: ByteArray, n: Int) {
        val g = gain
        val thr = 0.89f * 32768f                             // about -1 dBFS
        var peak = 0f
        var i = 0
        while (i + 1 < n) {
            val raw = ((b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)).toFloat()     // sign-extended 16-bit
            val x = raw * g
            val a = if (x < 0) -x else x
            if (a > peak) peak = a
            val need = if (a > thr) thr / a else 1f
            lim = if (need < lim) need else lim + (1f - lim) * 0.0006f        // instant attack, ~40 ms release
            val y = (x * lim).toInt().coerceIn(-32768, 32767)
            b[i] = (y and 0xFF).toByte(); b[i + 1] = ((y shr 8) and 0xFF).toByte()
            i += 2
        }
        level = (peak / 32768f).coerceAtMost(1f)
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
        MusicBed.encoder(false)
        try { inThread?.join(500); outThread?.join(500) } catch (_: Exception) {}
        closeMon()
        try { rec?.stop(); rec?.release() } catch (_: Exception) {}
        try { codec?.stop(); codec?.release() } catch (_: Exception) {}
        BtSco.stop(ctx)
        rec = null; codec = null; level = 0f; routed = ""
    }
}

/** Headphone monitoring helpers. Output is only ever sent to headphones, so the mic can never feed back. */
object Monitor {
    /** What the Audio tab shows under the switch. */
    @Volatile var status = ""
    /** Headphone chosen on the Audio tab ("" = automatic). */
    @Volatile var preferred = ""

    fun label(d: android.media.AudioDeviceInfo): String {
        val n = d.productName?.toString().orEmpty()
        val t = when (d.type) {
            android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC -> "phone mic"
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired headset"
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
            else -> "audio"
        }
        return if (n.isBlank() || n.equals(android.os.Build.MODEL, true)) t else "$t ($n)"
    }

    fun builtinMic(ctx: android.content.Context?): android.media.AudioDeviceInfo? {
        val am = ctx?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return null
        return am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    fun headphones(ctx: android.content.Context?): android.media.AudioDeviceInfo? {
        val all = allHeadphones(ctx)
        if (preferred.isNotBlank()) all.firstOrNull { label(it) == preferred }?.let { return it }
        return all.firstOrNull()
    }

    fun allHeadphones(ctx: android.content.Context?): List<android.media.AudioDeviceInfo> {
        val am = ctx?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return emptyList()
        val ok = HashSet(listOf(
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
            android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY, android.media.AudioDeviceInfo.TYPE_LINE_ANALOG,
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_HEARING_AID))
        if (android.os.Build.VERSION.SDK_INT >= 31) ok.add(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
        // Prefer the jack or Bluetooth over a USB device, so the USB mic is not also asked to play sound (can cause crackle).
        return am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in ok }
            .sortedBy { if (it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE || it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET) 1 else 0 }
    }

    fun track(dev: android.media.AudioDeviceInfo): android.media.AudioTrack? {
        val min = android.media.AudioTrack.getMinBufferSize(AudioEncoder.RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val size = maxOf(min, 4096) * 3
        fun build(lowLatency: Boolean): android.media.AudioTrack {
            val b = android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(AudioEncoder.RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(size)
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
            if (lowLatency) b.setPerformanceMode(android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            return b.build()
        }
        return try {
            val t = try { build(true) } catch (_: Exception) { build(false) }
            if (t.state != android.media.AudioTrack.STATE_INITIALIZED) { t.release(); status = "Could not open the headphone output"; null }
            else { t.preferredDevice = dev; t.setVolume(1f); t.play(); t }
        } catch (e: Exception) { status = "Could not open the headphone output: ${e.message}"; Diag.log("monitor: ${e.message}"); null }
    }
}

/** Streams already-finished stereo 16-bit 48 kHz PCM to headphones. Never touches the speaker. */
class MonitorOut(private val ctx: android.content.Context?) {
    private var track: android.media.AudioTrack? = null
    private var curLabel = ""
    private var check = 0
    private var ok = false

    /** Stereo little-endian 16-bit bytes. */
    fun write(b: ByteArray, n: Int) {
        try {
            if (check-- <= 0) {
                check = 40
                val h = Monitor.headphones(ctx)
                ok = h != null
                if (h != null && track != null && Monitor.label(h) != curLabel) close()
                if (h == null) { close(); Monitor.status = "No headphones found. Plug them in (wired, USB or Bluetooth)." }
                else if (track == null) {
                    track = Monitor.track(h); curLabel = Monitor.label(h)
                    if (track != null) Monitor.status = "You are hearing the input in: " + Monitor.label(h)
                }
            }
            if (ok) track?.write(b, 0, n, android.media.AudioTrack.WRITE_NON_BLOCKING)
        } catch (_: Exception) {}
    }

    /** Mono shorts -> stereo. */
    fun writeMono(s: ShortArray, n: Int, gain: Float) {
        val out = ByteArray(n * 4)
        for (i in 0 until n) {
            val v = (s[i] * gain).toInt().coerceIn(-32768, 32767)
            val lo = (v and 0xFF).toByte(); val hi = ((v shr 8) and 0xFF).toByte()
            out[i * 4] = lo; out[i * 4 + 1] = hi; out[i * 4 + 2] = lo; out[i * 4 + 3] = hi
        }
        write(out, out.size)
    }

    fun close() { try { track?.stop(); track?.release() } catch (_: Exception) {}; track = null; check = 0 }
}

/** Opens / closes the Bluetooth headset voice link (SCO) that a Bluetooth microphone needs. */
object BtSco {
    @Volatile var status = ""
    private var on = false
    private var oldMode = android.media.AudioManager.MODE_NORMAL

    @Synchronized fun start(ctx: android.content.Context?, dev: android.media.AudioDeviceInfo): Boolean {
        if (ctx == null) return false
        if (on) return true
        if (android.os.Build.VERSION.SDK_INT >= 31 &&
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, "android.permission.BLUETOOTH_CONNECT") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            status = "Allow 'Nearby devices' for Groove CamLink (phone Settings > Apps > Permissions) to use the Bluetooth mic."
            return false
        }
        val am = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        return try {
            oldMode = am.mode
            am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                // setCommunicationDevice wants the headset's OUTPUT side from Android's own list, not the microphone entry
                val cands = am.availableCommunicationDevices
                val target = cands.firstOrNull { it.address == dev.address && (it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == 26) }
                    ?: cands.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == 26 }
                Diag.log("Bluetooth mic: ${cands.size} call devices, using ${target?.productName}")
                if (target == null || !am.setCommunicationDevice(target)) { status = "Android refused to open the Bluetooth mic. Reconnect the headset and try again."; am.mode = oldMode; return false }
                Thread.sleep(1200)
            } else {
                @Suppress("DEPRECATION") run { am.startBluetoothSco(); am.isBluetoothScoOn = true }
                var t = 0
                @Suppress("DEPRECATION") while (!am.isBluetoothScoOn && t < 30) { Thread.sleep(100); t++ }
                Thread.sleep(1200)
            }
            on = true
            status = "Bluetooth mic connected (phone-call quality: Bluetooth only carries a narrow voice signal)"
            Diag.log("Bluetooth mic link opened")
            true
        } catch (e: Exception) { status = "Bluetooth mic failed: ${e.message}"; Diag.log(status); try { am.mode = oldMode } catch (_: Exception) {}; false }
    }

    @Synchronized fun stop(ctx: android.content.Context?) {
        if (!on || ctx == null) return
        val am = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else @Suppress("DEPRECATION") { am.stopBluetoothSco(); am.isBluetoothScoOn = false }
            am.mode = oldMode
        } catch (_: Exception) {}
        on = false
    }
}
