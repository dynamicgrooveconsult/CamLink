package com.camlink

enum class Mode(val label: String) {
    TCP_SERVER("Wi-Fi / USB cable  (phone is the server)"),
    SRT_LISTENER("SRT listener  (PC / OBS / vMix connects to phone)"),
    SRT_CALLER("SRT caller  (phone pushes to PC / OBS / vMix)"),
    SRT_BONDED("Bonded Wi-Fi + mobile data  (SRTLA)"),
    RTMP("Broadcast  (RTMP to YouTube, Facebook, Instagram, TikTok, custom)")
}

data class StreamConfig(
    val mode: Mode = Mode.TCP_SERVER,
    val cameraId: String = "",
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 30,
    val hevc: Boolean = true,
    val bitrateKbps: Int = 12000,
    val audio: Boolean = true,
    val audioKbps: Int = 128,
    val host: String = "",
    val port: Int = 5000,
    val srtLatencyMs: Int = 200,
    val passphrase: String = "",
    val streamId: String = "",
    val adaptive: Boolean = true,
    val name: String = "",
    val hubHost: String = "",
    val hubPort: Int = 8765,
    val hubPin: String = "",
    val record: Boolean = false,
    val rtmpTargets: List<RtmpTarget> = emptyList(),
    val audioDeviceId: Int = 0,
    val vertical: Boolean = false,
    val backup: Boolean = false,
)

object Clock {
    fun nowUs(): Long = android.os.SystemClock.elapsedRealtimeNanos() / 1000
}
