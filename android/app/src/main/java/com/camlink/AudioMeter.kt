package com.camlink

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/** Listens to the chosen microphone while nothing is streaming, only to show the level on screen. Nothing is sent or saved. */
class AudioMeter {
    @Volatile var level = 0f
    @Volatile private var running = false
    private var thread: Thread? = null
    var deviceId = -1
        private set

    val active: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(device: AudioDeviceInfo?) {
        stop()
        deviceId = device?.id ?: 0
        running = true
        thread = Thread({
            var r: AudioRecord? = null
            try {
                val rate = 48000
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) { running = false; return@Thread }
                r = AudioRecord(if (device == null) MediaRecorder.AudioSource.CAMCORDER else MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 2)
                if (r.state != AudioRecord.STATE_INITIALIZED) { running = false; return@Thread }
                if (device != null) r.preferredDevice = device
                r.startRecording()
                val buf = ShortArray(rate / 20)
                while (running) {
                    val n = r.read(buf, 0, buf.size)
                    if (n <= 0) { Thread.sleep(20); continue }
                    var peak = 0
                    for (i in 0 until n) { val a = Math.abs(buf[i].toInt()); if (a > peak) peak = a }
                    level = peak / 32768f
                }
            } catch (_: Exception) {
            } finally {
                try { r?.stop() } catch (_: Exception) {}
                try { r?.release() } catch (_: Exception) {}
                level = 0f; running = false
            }
        }, "audio-meter").also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        try { thread?.join(400) } catch (_: Exception) {}
        thread = null; level = 0f; deviceId = -1
    }
}
