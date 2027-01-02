package com.camlink

import android.os.Build
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaFormat
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Owns the whole pipeline: camera -> GPU -> encoders, which feed two independent consumers:
 *   - streaming: TS muxer -> network sink (Wi-Fi / USB / SRT / bonded)
 *   - recording: MP4 file on the phone
 * Either can be switched on and off at any time without disturbing the other. Both use the same encoded video and
 * audio frames and the same clock, so a recording stays in sync with the stream.
 */
object StreamEngine {
    @Volatile var streaming = false
        private set
    @Volatile var recording = false
        private set
    /** True while anything is live (stream and / or recording). */
    val running: Boolean get() = streaming || recording
    @Volatile var error: String? = null
    var cfg = StreamConfig()
    /** The settings the camera / encoders were actually started with. */
    @Volatile var pipeCfg = StreamConfig()
        private set

    private var camera: CameraController? = null
    private var camCfg: StreamConfig? = null
    private var video: VideoEncoder? = null
    private var audio: AudioEncoder? = null
    @Volatile private var tsMux: TsMuxer? = null
    @Volatile private var sink: Sink? = null
    private var abrThread: Thread? = null
    private var streamStartedMs = 0L
    @Volatile private var recStartedMs = 0L
    @Volatile private var recorder: Mp4Recorder? = null
    @Volatile private var rtmp: RtmpMulti? = null
    fun markAutoBackup() { autoBackup = true }
    /** Adds / removes destinations on the running stream. The camera, encoder and the other destinations keep going. Returns false if this is not an RTMP stream. */
    /** Starts the pre-recorded video from the beginning (GO LIVE / PLAY VIDEO NOW). */
    fun playFile() { if (FileMedia.active) FileMedia.play() }
    fun fileWaiting(): Boolean = FileMedia.active && streaming && FileMedia.hold

    fun syncDestinations(targets: List<RtmpTarget>): Boolean {
        val r = rtmp ?: return false
        if (!streaming) return false
        try {
            for (t in targets) if (!r.hasTarget(t.id)) r.addTarget(t)
            val keep = targets.map { it.id }.toSet()
            for (id in r.statuses().keys) if (id !in keep) r.removeTarget(id)
        } catch (e: Throwable) { Diag.log("syncDestinations: $e") }
        return true
    }
    fun rtmpStatuses(): Map<String, String> = rtmp?.statuses() ?: emptyMap()
    @Volatile var lastSaved: String? = null
    private var appCtx: Context? = null
    private var cams: List<CamInfo> = emptyList()
    @Volatile var activityVisible = false
    @Volatile var muted = false
    @Volatile var monitor = false
    @Volatile var gain = 1.0f
    @Volatile var torchWanted = false
    @Volatile var lensError: String? = null

    private class PreviewOut(val surface: Surface, val fit: GlRotator.Fit)
    private val previews = java.util.concurrent.ConcurrentHashMap<String, PreviewOut>()

    // Picture orientation: 0 = automatic (follows how the phone is held), 1..4 = fixed 0/90/180/270 degrees clockwise
    @Volatile var orientMode = 0
    @Volatile private var deviceOrient = 0
    /** One-time calibration (degrees clockwise) added in automatic mode; set with the rotate button. */
    @Volatile var autoOffset = 0
    private var gl: GlRotator? = null
    private var orientListener: android.view.OrientationEventListener? = null

    /** How far the screen is turned from its natural position (0/90/180/270). Set by the screen. */
    @Volatile var displayDeg = 0

    /** Degrees clockwise to turn the camera picture so it is upright for the STREAM / recording (follows how the phone is held). */
    @Volatile private var lockedOrient = -1
    /** The picture follows how the phone is really held, also while live, so OBS always sees the same upright picture as the phone screen. */
    private fun liveOrient(): Int = deviceOrient

    // ------------------------------------------------------------------ camera mixer (camera 1 = the main camera, camera 2 = an extra one)
    private var camera2: CameraController? = null
    /** The id of camera 2 that the person chose ("" = mixer off). Survives a camera restart. */
    @Volatile var mixCamId = ""
    @Volatile var mixStatus = ""
    @Volatile var mixOnB = false
    @Volatile private var mixGen = 0

    /** Cameras that can really run as camera 2 next to camera 1. Two phone cameras only if this phone allows them together; a USB camera always. */
    fun mixCandidates(ctx: Context): List<CamInfo> {
        val c1 = camera1Id()
        val all = try { CameraCatalog.list(ctx.applicationContext) } catch (_: Exception) { emptyList() }
        cams = all
        val conc: Set<Set<String>> = try {
            if (Build.VERSION.SDK_INT >= 30) (ctx.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager).concurrentCameraIds else emptySet()
        } catch (_: Throwable) { emptySet() }
        val c1Usb = c1.startsWith(UvcCatalog.PREFIX)
        return all.filter { it.id != FileMedia.ID && it.id != c1 }.filter { c ->
            c.id.startsWith(UvcCatalog.PREFIX) || c.label.startsWith("External") || c1Usb ||
                (c1.isNotEmpty() && conc.any { c.id in it && c1 in it })
        }
    }

    fun cameraList(ctx: Context): List<CamInfo> {
        if (cams.isEmpty()) cams = try { CameraCatalog.list(ctx.applicationContext) } catch (_: Exception) { emptyList() }
        return cams
    }
    fun camera1Id(): String = camCfg?.cameraId ?: ""
    fun mixReady(): Boolean = camera2?.ready == true && gl?.secondActive() == true
    fun mixLoad(): Float = gl?.drawMsAvg ?: 0f

    private fun angleOfB(key: String): Int {
        if (orientMode in 1..4) return (orientMode - 1) * 90
        val cam = camera2 ?: return 0
        val sensor = cam.sensorOrientation
        val preview = key != "home" && previews.containsKey(key)
        return when {
            cam.external -> sensor % 360
            cam.frontFacing -> if (preview) (sensor + displayDeg + 180) % 360 else (sensor - liveOrient() + 360 + 180) % 360
            else -> if (preview) (sensor - displayDeg + 360 + 360) % 360 else (sensor + liveOrient()) % 360
        }
    }

    /** Choose camera 2 ("" turns the mixer off). Call from a background thread. */
    fun setCamera2(ctx: Context, id: String) {
        mixCamId = id
        if (id.isEmpty()) { closeCamera2(); mixStatus = ""; return }
        openCamera2(ctx.applicationContext)
    }

    @Synchronized
    private fun openCamera2(ctx: Context) {
        val id = mixCamId
        if (id.isEmpty()) return
        val rot = gl
        if (rot == null) { mixStatus = "Camera 2 starts when the camera preview is on."; return }
        if (id == camCfg?.cameraId) { mixStatus = "Camera 2 must be a different camera from camera 1."; return }
        closeCamera2()
        mixStatus = "Camera 2 is starting..."
        val surf = rot.enableSecond(1280, 720)
        if (surf == null) { mixStatus = "Camera 2 could not start (GPU)."; return }
        val cam = CameraController(ctx)
        camera2 = cam
        cam.stillWanted = 0
        cam.encoderSizeHint = 1280 to 720
        cam.onSourceSize = { w, h -> gl?.setSourceSizeB(w, h) }
        rot.angleProviderB = { k -> angleOfB(k) }
        try {
            cam.open(id, minOf(30, camCfg?.fps ?: 30), surf, null) { msg, _ ->
                mixStatus = "Camera 2: $msg"
                Diag.log("Camera 2 failed: $msg")
                if (camera2 === cam) { gl?.mixB = 0f; mixOnB = false; closeCamera2(); mixCamId = mixCamId }
            }
        } catch (e: Throwable) {
            mixStatus = "Camera 2 could not open: ${Diag.why(e)}"
            closeCamera2()
        }
    }

    private fun closeCamera2() {
        mixGen++
        mixOnB = false
        gl?.mixB = 0f
        val c = camera2; camera2 = null
        try { c?.close() } catch (_: Exception) {}
        try { gl?.disableSecond() } catch (_: Exception) {}
    }

    /** Put camera 1 or camera 2 on air. [fade] blends over half a second instead of cutting. */
    fun mixTo(toB: Boolean, fade: Boolean) {
        val g = gl ?: return
        if (toB && !mixReady()) { mixStatus = "Camera 2 is not ready yet."; return }
        val gen = ++mixGen
        mixOnB = toB
        val to = if (toB) 1f else 0f
        if (!fade) { g.mixB = to; return }
        val from = g.mixB
        Thread {
            for (i in 1..15) { if (gen != mixGen) return@Thread; g.mixB = from + (to - from) * i / 15f; try { Thread.sleep(33) } catch (_: Exception) {} }
            if (gen == mixGen) g.mixB = to
        }.start()
    }

    fun mixSetLevel(x: Float) { if (!mixReady()) return; mixGen++; gl?.mixB = x.coerceIn(0f, 1f); mixOnB = x >= 0.5f }
    fun mixLevel(): Float = gl?.mixB ?: 0f

    private fun streamAngle(): Int {
        if (orientMode in 1..4) return (orientMode - 1) * 90
        val cam = camera ?: return 0
        val sensor = cam.sensorOrientation
        val dev = liveOrient()
        val base = if (cam.external) sensor % 360 else if (cam.frontFacing) (sensor - dev + 360 + 180) % 360 else (sensor + dev) % 360
        return (base + autoOffset) % 360
    }

    /** Same for what is drawn on THIS screen (follows how the screen is turned, so it is always upright for the person looking). */
    private fun previewAngle(): Int {
        if (orientMode in 1..4) return (orientMode - 1) * 90
        val cam = camera ?: return 0
        val sensor = cam.sensorOrientation
        val base = if (cam.external) sensor % 360 else if (cam.frontFacing) (sensor + displayDeg + 180) % 360 else (sensor - displayDeg + 360 + 360) % 360
        return (base + autoOffset) % 360
    }

    /** The sent / recorded frame is always landscape (e.g. 1920x1080); an upright phone fills it by cropping, never with black bars. */
    fun pictureLandscape(): Boolean = true

    /** Degrees clockwise to turn a still photo upright, for how the phone is held now. */
    private fun stillOrientation(): Int {
        if (orientMode in 1..4) return (orientMode - 1) * 90
        val cam = camera ?: return 0
        val s = cam.sensorOrientation
        if (cam.external) return s % 360
        val dev = liveOrient()
        return if (cam.frontFacing) (s - dev + 360) % 360 else (s + dev) % 360
    }

    /**
     * Take a photo. Phone camera: full-resolution JPEG (and RAW if chosen) while the video keeps running.
     * USB camera, or if the phone cannot do it: a clean frame at the video size. [done] gets a one-line message (any thread).
     */
    fun takePhoto(ctx: Context, done: (String) -> Unit) {
        val app = ctx.applicationContext
        val mode = app.getSharedPreferences("camlink", Context.MODE_PRIVATE).getInt("photoMode", 0)      // 0 JPEG, 1 RAW+JPEG, 2 frame grab
        val cam = camera
        if (cam == null || gl == null) { done("Camera is not running yet"); return }
        Thread {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            try {
                if (mode != 2 && !cam.usingUvc && cam.stillReady) {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    var res: CameraController.StillResult? = null
                    var err: String? = null
                    cam.takeStill(mode == 1 && cam.rawReady, stillOrientation()) { r, e -> res = r; err = e; latch.countDown() }
                    if (latch.await(10, java.util.concurrent.TimeUnit.SECONDS) && res != null) {
                        val r = res!!
                        val where = PhotoSaver.save(app, "CamLink_$stamp.jpg", "image/jpeg") { it.write(r.jpeg!!) }
                        val raw = r.dng?.let { d -> PhotoSaver.save(app, "CamLink_$stamp.dng", "image/x-adobe-dng") { it.write(d) } }
                        done(if (where != null) "Photo saved (${r.width}x${r.height}${if (raw != null) ", JPEG + RAW" else ""}) in $where" else "Could not save the photo")
                        return@Thread
                    }
                    Diag.log("Photo: still stream failed (${err ?: "timeout"}), using a frame grab")
                }
                val bmp = grabFrame()
                if (bmp == null) { done("Could not take the photo"); return@Thread }
                val where = PhotoSaver.save(app, "CamLink_$stamp.jpg", "image/jpeg") { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 100, it) }
                done(if (where != null) "Photo saved (${bmp.width}x${bmp.height}) in $where" else "Could not save the photo")
            } catch (e: Throwable) { done("Photo failed: ${e.message}") }
        }.start()
    }

    /** One clean (no ticker / logo) upright frame at the video size, taken from the GPU stage. */
    private fun grabFrame(): android.graphics.Bitmap? {
        val g = gl ?: return null
        val c = camCfg
        val w = (c?.width ?: 1920).let { if (it % 2 == 0) it else it - 1 }
        val h = (c?.height ?: 1080).let { if (it % 2 == 0) it else it - 1 }
        val reader = android.media.ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 3)
        val latch = java.util.concurrent.CountDownLatch(1)
        var out: android.graphics.Bitmap? = null
        var n = 0
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                if (++n >= 2 && out == null) {              // skip the first frames while the new output settles
                    val pl = img.planes[0]
                    val bw = pl.rowStride / pl.pixelStride
                    val tmp = android.graphics.Bitmap.createBitmap(bw, img.height, android.graphics.Bitmap.Config.ARGB_8888)
                    tmp.copyPixelsFromBuffer(pl.buffer)
                    out = if (bw == img.width) tmp else android.graphics.Bitmap.createBitmap(tmp, 0, 0, img.width, img.height)
                    latch.countDown()
                }
            } finally { img.close() }
        }, Handler(Looper.getMainLooper()))
        g.addOutput("snap", reader.surface, GlRotator.Fit.COVER, false) { streamAngle() }
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        g.removeOutput("snap")
        reader.close()
        return out
    }

    private fun startOrientation(ctx: Context) {
        orientListener?.disable()
        val l = object : android.view.OrientationEventListener(ctx) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val q = ((o + 45) / 90 * 90) % 360
                val diff = Math.min(Math.abs(o - deviceOrient), 360 - Math.abs(o - deviceOrient))
                if (q != deviceOrient && diff > 55) deviceOrient = q
            }
        }
        if (l.canDetectOrientation()) l.enable()
        orientListener = l
    }

    // fps measurement for telemetry
    private var fpsMarkFrames = 0L
    private var fpsMarkTime = 0L
    private var fpsValue = 0.0

    // what the control channel was last started with (avoid needless restarts)
    private var controlKey = ""
    private var controlName = ""
    private var controlMode = Mode.TCP_SERVER
    private var controlPort = 5000

    fun controller() = camera

    // pro camera settings remembered here so they survive a camera restart
    @Volatile var proFocusManual = false
    @Volatile var proFocus = 0f
    @Volatile var proAwb = android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_AUTO
    fun applyPro() {
        camera?.let { it.focusManual = proFocusManual; it.focusNorm = proFocus; it.awbMode = proAwb; it.applySettings() }
    }

    // ------------------------------------------------------------------ stream health
    class Health(val level: Int, val title: String, val lines: List<String>, val warnings: List<String>)

    @Volatile private var autoBackup = false
    @Volatile private var lastFrames = -1L
    @Volatile private var lastFrameChange = 0L
    @Volatile private var lastRestart = 0L

    @Volatile private var encDelayMs = 0.0
    class Stats(val level: Int, val kbps: Int, val fps: Double, val queueMs: Long, val delayMs: Int)
    /** Real measured numbers for the Studio panel; delayMs = -1 when not known. */
    fun stats(): Stats {
        val h = health()
        val cur = ((video?.currentBitrate ?: 0) / 1000)
        val q = if (cur > 0) (sink?.pendingBytes() ?: 0L) * 8 / cur else 0L
        val buf = if (pipeCfg.mode == Mode.TCP_SERVER) 0 else if (pipeCfg.mode == Mode.RTMP) 0 else pipeCfg.srtLatencyMs
        val d = if (streaming && encDelayMs > 0 && pipeCfg.mode != Mode.RTMP) (encDelayMs + q + buf).toInt() else -1
        return Stats(h.level, cur, fpsValue, q, d)
    }
    fun health(): Health {
        val v = video
        val target = (if (pipeCfg.bitrateKbps > 0) pipeCfg.bitrateKbps else 1)
        val cur = (v?.currentBitrate ?: 0) / 1000
        val pct = cur * 100 / target
        val queueMs = if (cur > 0) (sink?.pendingBytes() ?: 0L) * 8 / cur else 0L
        val fps = fpsValue
        val lines = ArrayList<String>()
        val warn = ArrayList<String>()
        var level = 0
        lines += "Video  ${cur} kbps of ${target} kbps  (${pct}%)   ${"%.0f".format(fps)} fps   ${pipeCfg.width}x${pipeCfg.height}"
        lines += "Delay in the send queue  ${queueMs} ms"
        val net = sink?.status().orEmpty()
        if (net.isNotEmpty()) lines += net
        if (streaming && pipeCfg.mode != Mode.RTMP && encDelayMs > 0) {
            val buf = if (pipeCfg.mode == Mode.TCP_SERVER) 0 else pipeCfg.srtLatencyMs
            val phone = (encDelayMs + queueMs + buf).toInt()
            lines += "Video delay leaving the phone  $phone ms  (camera+encoder ${encDelayMs.toInt()}, send queue $queueMs" + (if (buf > 0) ", SRT buffer $buf" else "") + ")"
            lines += "OBS / vMix: if your sound comes from a mixer, set its Sync Offset to about ${phone + 80} ms, then fine-tune with a clap"
        }
        if (pct < 50 || queueMs > 1500 || (streaming && fps in 0.1..14.0)) level = 2
        else if (pct < 80 || queueMs > 400) level = 1
        try {
            val i = appCtx?.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (i != null) {
                val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val chg = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) > 0
                val pctB = if (lvl >= 0 && scale > 0) lvl * 100 / scale else -1
                if (pctB >= 0) {
                    lines += "Battery  $pctB%  " + if (chg) "(charging)" else "(on battery)"
                    if (!chg && pctB <= 15) { warn += "Battery low ($pctB%) - plug in power now"; level = maxOf(level, 1) }
                }
            }
        } catch (_: Exception) {}
        if (thermalStatus() >= 3) { warn += "Phone is hot - move it to shade, or lower the resolution"; level = maxOf(level, 1) }
        val title = when (level) { 0 -> "Stream health: GOOD"; 1 -> "Stream health: FAIR"; else -> "Stream health: POOR" }
        if (level == 2) warn += "Connection is struggling - move closer to the router or lower the quality"
        return Health(level, title, lines, warn)
    }

    /** Turn the picture a quarter turn clockwise (fixed modes step 0/90/180/270; automatic mode shifts its calibration). */
    fun rotateQuarter() {
        if (orientMode in 1..4) orientMode = (orientMode % 4) + 1 else autoOffset = (autoOffset + 90) % 360
    }

    /** Free the camera for another app/screen (e.g. the QR scanner) when nothing is live, and forget stale preview errors. */
    @Synchronized
    fun releaseCameraForOtherScreen() {
        if (!streaming && !recording) { teardownCamera(); error = null }
    }

    fun clearError() { if (!streaming && !recording) error = null }
    fun audioMute(m: Boolean) { muted = m; audio?.muted = m }
    fun audioMonitor(on: Boolean) { monitor = on; audio?.monitor = on }
    fun audioOffset(ms: Int) { audio?.userOffsetUs = ms * 1000L }
    fun audioGain(g: Float) { gain = g; audio?.gain = g }
    fun audioRouted(): String = audio?.routed.orEmpty()
    fun audioLevel(): Float = audio?.level ?: 0f
    fun hasAudioPipeline(): Boolean = audio != null
    fun cameraList(): List<CamInfo> = cams

    // ------------------------------------------------------------------ control channel

    private val host = object : ControlHost {
        override fun clockUs() = Clock.nowUs()

        override fun hello(): JSONObject {
            val o = JSONObject()
            o.put("name", controlName.ifBlank { "Android" })
            o.put("platform", "android")
            o.put("app", "0.25.2")
            o.put("video_port", controlPort)
            o.put("mode", modeString(controlMode))
            val arr = JSONArray()
            for (c in cams) arr.put(JSONObject().put("id", c.id).put("label", c.label))
            o.put("cams", arr)
            o.put("res", "${pipeCfg.width}x${pipeCfg.height}")
            o.put("fps", cfg.fps)
            o.put("streaming", streaming)
            return o
        }

        override fun telemetry(): JSONObject {
            val o = JSONObject()
            o.put("app", "0.25.2")
            o.put("frame", if (streaming || recording) "${pipeCfg.width}x${pipeCfg.height}" else JSONObject.NULL)
            val ctx = appCtx
            if (ctx != null) {
                val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (i != null) {
                    val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    o.put("battery", if (lvl >= 0 && scale > 0) lvl * 100 / scale else JSONObject.NULL)
                    o.put("charging", i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) > 0)
                    val t = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                    o.put("temp_c", if (t == Int.MIN_VALUE) JSONObject.NULL else t / 10.0)
                }
                o.put("thermal", thermalName(thermalStatus()))
            }
            val cam = camera
            o.put("torch", cam?.torch ?: torchWanted)
            o.put("zoom", (cam?.zoom ?: 1f).toDouble())
            o.put("ev", (cam?.evNorm ?: 0.5f).toDouble())
            o.put("lock", cam?.lockExposureFocus ?: false)
            o.put("mute", muted)
            val rec = recorder
            o.put("rec", rec != null)
            o.put("rec_mb", if (rec != null) rec.bytes / 1048576.0 else 0.0)
            o.put("level", (audio?.level ?: 0f).toDouble())
            o.put("lens", cam?.currentId ?: cfg.cameraId)
            o.put("bitrate_kbps", (video?.currentBitrate ?: 0) / 1000)
            o.put("fps", fpsValue)
            o.put("streaming", streaming)
            lensError?.let { o.put("lens_error", it) }
            return o
        }

        override fun applySet(msg: JSONObject) {
            val cam = camera
            if (msg.has("mute")) audioMute(msg.optBoolean("mute"))
            if (msg.has("record")) setRecord(msg.optBoolean("record"))
            if (cam == null) {
                if (msg.has("torch")) torchWanted = msg.optBoolean("torch")
                return
            }
            if (msg.has("torch")) { torchWanted = msg.optBoolean("torch"); cam.torch = torchWanted }
            if (msg.has("zoom")) zoomTo(msg.optDouble("zoom", 1.0).toFloat())
            if (msg.has("ev")) cam.applyEvNorm(msg.optDouble("ev", 0.5).toFloat())
            if (msg.has("lock")) cam.lockExposureFocus = msg.optBoolean("lock")
            if (msg.has("lens")) switchLens(msg.optString("lens"))
            cam.applySettings()
        }
    }

    private fun modeString(m: Mode) = when (m) {
        Mode.TCP_SERVER -> "tcp"; Mode.SRT_LISTENER -> "srt-listener"
        Mode.SRT_CALLER -> "srt-caller"; Mode.SRT_BONDED -> "bonded"; Mode.RTMP -> "rtmp"
    }

    private fun thermalStatus(): Int = try {
        if (android.os.Build.VERSION.SDK_INT >= 29) (appCtx?.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus else 0
    } catch (_: Throwable) { 0 }

    private fun thermalName(s: Int) = when {
        s <= 1 -> "nominal"; s == 2 -> "fair"; s == 3 -> "serious"; else -> "critical"
    }

    /** Start (or keep) the control channel. Called when the app opens and again when streaming starts. */
    @Synchronized
    fun ensureControl(ctx: Context, hubHost: String, hubPort: Int, pin: String, name: String, mode: Mode, videoPort: Int) {
        appCtx = ctx.applicationContext
        if (cams.isEmpty()) cams = try { CameraCatalog.list(ctx) } catch (_: Exception) { emptyList() }
        controlName = name; controlMode = mode; controlPort = videoPort
        val key = "$hubHost|$hubPort|$pin"
        if (key == controlKey && Control.connected) return
        if (key != controlKey || !Control.running) {
            controlKey = key
            Control.start(host, hubHost, hubPort, pin)
        }
    }

    @Synchronized
    fun releaseControlIfIdle() {
        if (!streaming && !recording && !activityVisible) { Control.stop(); controlKey = "" }
    }

    // ------------------------------------------------------------------ recording / lens

    /** Used by the Hub's remote "record" command: goes through the service so it also works with the screen off. */
    fun setRecord(on: Boolean) {
        val ctx = appCtx ?: return
        try {
            ctx.startForegroundService(Intent(ctx, StreamService::class.java)
                .setAction(if (on) StreamService.ACTION_REC_START else StreamService.ACTION_REC_STOP))
        } catch (_: Exception) { }
    }

    fun recordingBytes(): Long = recorder?.bytes ?: 0L
    fun recordingName(): String? = recorder?.displayName
    fun recordSeconds(): Long = if (recording) (System.currentTimeMillis() - recStartedMs) / 1000 else 0
    fun streamSeconds(): Long = if (streaming) (System.currentTimeMillis() - streamStartedMs) / 1000 else 0

    // ---------------- smooth zoom: the target moves instantly, the real zoom glides toward it (no jumps)
    @Volatile var zoomTarget = 1f
    private var zoomThread: Thread? = null

    fun zoomRange(): Pair<Float, Float> {
        var info = cams.firstOrNull { it.id == camera?.currentId }
        if (info == null) {                                        // list not loaded yet (or a USB camera was plugged in later): load it now
            try { appCtx?.let { cams = CameraCatalog.list(it) } } catch (_: Throwable) {}
            info = cams.firstOrNull { it.id == camera?.currentId }
        }
        return (info?.zoomMin ?: 1f) to (info?.zoomMax ?: 1f)
    }
    fun zoomNow(): Float = camera?.zoom ?: 1f

    @Synchronized
    fun zoomTo(z: Float) {
        val (lo, hi) = zoomRange()
        zoomTarget = z.coerceIn(lo, maxOf(lo, hi))
        if (zoomThread?.isAlive == true) return
        zoomThread = Thread({
            var idle = 0
            while (idle < 40) {
                val cam = camera ?: break
                val t = zoomTarget
                val cur = cam.zoom
                if (Math.abs(t - cur) < 0.003f * cur) {
                    if (cur != t) { cam.zoom = t; cam.applySettings() }
                    idle++
                } else {
                    idle = 0
                    cam.zoom = if (Math.abs(t - cur) < 0.01f * cur) t else (cur * Math.pow((t / cur).toDouble(), 0.2)).toFloat()
                    cam.applySettings()
                }
                try { Thread.sleep(20) } catch (_: InterruptedException) { break }
            }
        }, "zoom").also { it.isDaemon = true; it.start() }
    }
    fun zoomBy(f: Float) = zoomTo(zoomTarget * f)

    private fun switchLens(id: String) {
        val cam = camera ?: return
        val c = camCfg ?: return
        if (id.isBlank() || id == cam.currentId) return
        val info = cams.firstOrNull { it.id == id }
        if (info == null || !info.sizes.contains(c.width to c.height)) {
            lensError = "Lens $id does not support ${c.width}x${c.height}"
            return
        }
        lensError = null
        zoomTarget = 1f
        cam.switchTo(id, c.fps)
    }


    // ------------------------------------------------------------------ resolution safety net

    /** Set when the engine had to lower the resolution; the screen picks it up and shows the new value. */
    @Volatile var cappedTo: Pair<Int, Int>? = null
    @Volatile var notice: String? = null
    private val maxWidth = HashMap<String, Int>()
    @Volatile private var building = false

    private fun sizeLadder(c: StreamConfig): List<Pair<Int, Int>> {
        val cam = cams.firstOrNull { it.id == c.cameraId }
        val base = (cam?.sizes ?: listOf(3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720))
        val cap = maxWidth[c.cameraId] ?: Int.MAX_VALUE
        return base.filter { it.first <= minOf(c.width, cap) }.sortedByDescending { it.first }
            .ifEmpty { listOf(1280 to 720) }
    }

    private fun mbpsFor(w: Int) = when { w >= 3840 -> 20; w >= 2560 -> 12; w >= 1920 -> 6; else -> 4 }

    private fun withSize(c: StreamConfig, s: Pair<Int, Int>): StreamConfig =
        if (s.first == c.width) c else c.copy(width = s.first, height = s.second,
            bitrateKbps = minOf(c.bitrateKbps, mbpsFor(s.first) * 1000))

    /** Apply "this camera cannot do that size" knowledge learned earlier. */
    private fun clamp(c: StreamConfig): StreamConfig {
        val cap = maxWidth[c.cameraId] ?: return c
        return if (c.width > cap) withSize(c, sizeLadder(c).first()) else c
    }

    private fun lowerResolution(c: StreamConfig, why: String): StreamConfig? {
        val next = sizeLadder(c.copy(width = c.width - 1)).firstOrNull { it.first < c.width } ?: return null
        maxWidth[c.cameraId] = next.first
        val nc = withSize(c, next)
        cappedTo = next
        notice = "${c.height}p failed: ${why.take(70)} - using ${next.second}p"
        Diag.log(notice!!)
        return nc
    }

    private class CamFail(msg: String, val transient: Boolean) : Exception(msg)
    @Volatile private var previewRetries = 0

    /** The person picked a size again: forget what we learned about limits so it gets a fresh try. */
    fun resetCaps() { maxWidth.clear(); notice = null; cappedTo = null; previewRetries = 0 }

    /** Camera could not open / configure (called by the camera object that failed). */
    private fun onCamError(src: CameraController, c: StreamConfig, msg: String, transient: Boolean) {
        Diag.log("camera ${c.width}x${c.height}: $msg")
        if (src !== camera) return                    // an old camera object going away: not a real problem
        if (streaming || recording || building) { if (!building) error = msg; return }
        Thread {
            synchronized(this) {
                if (src !== camera) return@synchronized
                val ctx = appCtx ?: return@synchronized
                try {
                    if (transient && previewRetries++ < 3) {          // camera busy: just try the same size again
                        teardownCamera(); Thread.sleep(700); openCamera(ctx, c)
                    } else {
                        val nc = lowerResolution(c, msg)
                        if (nc == null) { error = msg; return@synchronized }
                        teardownCamera(); Thread.sleep(300); openCamera(ctx, nc)
                    }
                } catch (e: Throwable) { error = Diag.why(e) }
            }
        }.start()
    }

    /** Build encoders; if this phone refuses the size, drop to the next smaller one automatically. */
    val hasCap: Boolean get() = maxWidth.isNotEmpty()

    private fun ensurePipelineSafe(ctx: Context, c0: StreamConfig): StreamConfig {
        if (!streaming && !recording) { maxWidth.clear(); notice = null }     // every start tries the size you chose first
        var c = clamp(c0)
        var last: Throwable? = null
        var retries = 0
        repeat(7) {
            try {
                building = true
                ensurePipeline(ctx, c)
                val cam = camera
                var w = 0
                while (cam != null && !cam.ready && cam.failMsg == null && w < 15000) { Thread.sleep(50); w += 50 }   // slow phones need several seconds to open the camera
                if (cam != null && !cam.ready) throw CamFail(cam.failMsg ?: "Camera did not start", cam.failTransient)
                building = false
                return c
            }
            catch (e: Throwable) {
                building = false
                last = e
                Diag.log("start ${c.width}x${c.height} ${if (c.hevc) "HEVC" else "H.264"}: ${Diag.why(e)}")
                try { teardownPipeline() } catch (_: Exception) {}
                teardownCamera()
                if (e is CamFail && e.transient && retries < 2) {      // camera busy right after closing: wait and retry the same size
                    retries++; Thread.sleep(800); return@repeat
                }
                retries = 0
                val nc = lowerResolution(c, Diag.why(e)) ?: throw e
                c = nc
            }
        }
        throw last ?: IllegalStateException("Could not start the encoder")
    }

    // ------------------------------------------------------------------ camera + preview

    private fun sameCapture(a: StreamConfig, b: StreamConfig) =
        a.cameraId == b.cameraId && a.width == b.width && a.height == b.height && a.fps == b.fps

    /** Show the camera in the app while nothing is live. Does nothing while a stream / recording is running. */
    @Synchronized
    fun startPreview(ctx: Context, c0: StreamConfig) {
        appCtx = ctx.applicationContext
        val c = clamp(c0)
        previewRetries = 0
        appCtx = ctx.applicationContext
        val have = camCfg
        if (video != null) {                                          // live: swap the lens without stopping the stream
            if (camera != null && have != null && have.cameraId != c.cameraId) {
                switchLens(c.cameraId)
                if (lensError == null) camCfg = have.copy(cameraId = c.cameraId)
                else notice = lensError
            }
            return
        }
        if (camera != null && have != null && sameCapture(have, c)) return
        teardownCamera()
        try { openCamera(ctx.applicationContext, c) } catch (e: Throwable) { error = Diag.why(e); Diag.log("preview: ${Diag.why(e)}"); teardownCamera() }
    }

    /** The app went to the background with nothing live: release the camera. */
    @Synchronized
    fun releasePreviewIfIdle() {
        if (!streaming && !recording) teardownCamera()
    }

    fun addPreview(key: String, surface: Surface, fit: GlRotator.Fit) {
        previews[key] = PreviewOut(surface, fit)
        gl?.addOutput(key, surface, GlRotator.Fit.COVER, false) { if (key == "home") streamAngle() else previewAngle() }
    }

    fun removePreview(key: String) {
        previews.remove(key)
        gl?.removeOutput(key)
    }

    private fun openCamera(ctx: Context, c: StreamConfig) {
        appCtx = ctx.applicationContext
        if (cams.isEmpty()) cams = try { CameraCatalog.list(ctx) } catch (_: Exception) { emptyList() }
        val cam = CameraController(ctx)
        camera = cam
        cam.onDigitalZoom = { z -> gl?.digitalZoom = z }
        cam.stillWanted = when (ctx.getSharedPreferences("camlink", Context.MODE_PRIVATE).getInt("photoMode", 0)) { 1 -> 2; 2 -> 0; else -> 1 }
        zoomTarget = 1f
        camCfg = c
        cam.torch = torchWanted
        cam.focusManual = proFocusManual; cam.focusNorm = proFocus; cam.awbMode = proAwb
        startOrientation(ctx)
        val rot = GlRotator(c.width, c.height) { streamAngle() }
        rot.start()
        gl = rot
        for ((k, p) in previews) rot.addOutput(k, p.surface, GlRotator.Fit.COVER, false) { if (k == "home") streamAngle() else previewAngle() }
        cam.encoderSizeHint = c.width to c.height
        cam.onSourceSize = { w, h -> rot.setSourceSize(w, h) }
        cam.onFileEnded = {
            if (streaming || recording) Thread { error = "The video finished, so the live has ended."; fileEnded = true; try { stopAll() } catch (_: Throwable) {} }.start()
            else cam.restartFile()
        }
        cam.open(c.cameraId, c.fps, rot.cameraSurface!!, null) { msg, tr -> onCamError(cam, c, msg, tr) }
        if (mixCamId.isNotEmpty()) Thread { try { openCamera2(ctx) } catch (_: Throwable) {} }.start()
    }

    private fun teardownCamera() {
        try { closeCamera2() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { orientListener?.disable() } catch (_: Exception) {}
        orientListener = null
        try { gl?.release() } catch (_: Exception) {}
        gl = null; camera = null; camCfg = null
    }

    // ------------------------------------------------------------------ encoders (shared by stream and recording)

    private fun ensurePipeline(ctx: Context, c: StreamConfig) {
        FileMedia.active = c.cameraId == FileMedia.ID
        if (video != null) return                                   // already running: join it
        appCtx = ctx.applicationContext
        val have = camCfg
        if (camera == null || have == null || !sameCapture(have, c)) { teardownCamera(); openCamera(ctx.applicationContext, c) }
        val rot = gl ?: throw IllegalStateException("Camera could not start")

        // All cameras share one timestamp origin when the hub has synced our clock.
        val clockStart = if (Control.clockSynced) Control.epochUs - Control.offsetUs else Clock.nowUs()

        // The frame is always the landscape size you chose (e.g. 1920x1080), upright, filling the frame.
        val ec = if (c.vertical) c.copy(width = c.height, height = c.width) else c      // vertical 9:16: same camera, portrait frame

        encDelayMs = 0.0
        val v = VideoEncoder(ec, clockStart) { data, pts, key, config ->
            val p = maxOf(0L, pts)
            val encMs = (Clock.nowUs() - clockStart - p) / 1000.0           // capture -> encoded, on this phone
            if (encMs in 0.0..3000.0) encDelayMs = if (encDelayMs <= 0.0) encMs else encDelayMs * 0.95 + encMs * 0.05
            tsMux?.writeVideo(data, p, key, config)
            rtmp?.video(data, p, key, config)
            recorder?.writeVideo(data, p, key)
        }
        v.start()
        video = v
        if (c.audio) {
            val a = AudioEncoder(c.audioKbps, clockStart, appCtx, c.audioDeviceId) { aac, pts ->
                val p = maxOf(0L, pts)
                tsMux?.writeAudio(aac, p)
                rtmp?.audio(aac, p)
                recorder?.writeAudio(aac, p)
            }
            a.muted = muted
            a.monitor = monitor
            a.gain = gain
            a.start()
            audio = a
        }
        rot.addOutput("enc", v.inputSurface, GlRotator.Fit.COVER, true) { streamAngle() }
        pipeCfg = ec
        fpsMarkFrames = 0; fpsMarkTime = System.currentTimeMillis(); fpsValue = 0.0
    }

    private fun teardownPipeline() {
        try { gl?.removeOutput("enc") } catch (_: Exception) {}
        try { video?.stop() } catch (_: Exception) {}
        try { audio?.stop() } catch (_: Exception) {}
        video = null; audio = null
        if (!activityVisible) teardownCamera()
    }

    // ------------------------------------------------------------------ streaming

    @Synchronized
    fun startStream(ctx: Context, c: StreamConfig) {
        if (streaming) return
        cfg = c
        error = null
        lensError = null
        appCtx = ctx.applicationContext
        try {
            val hubHost = if (c.hubHost.isNotBlank()) c.hubHost
                else if (c.host.isNotBlank()) c.host else ""
            if (c.mode != Mode.RTMP) ensureControl(ctx, hubHost, c.hubPort, c.hubPin, c.name.ifBlank { c.streamId }, c.mode, c.port)

            // Wait briefly for the hub's clock message so all cameras share one timestamp origin.
            if (video == null) {
                var waited = 0
                while (Control.connected && !Control.clockSynced && waited < 3000) { Thread.sleep(100); waited += 100 }
            }
            lastFrames = -1L; lastFrameChange = System.currentTimeMillis()
            if (c.cameraId == FileMedia.ID) { FileMedia.hold = true; camera?.restartFile() }     // a pre-recorded video always starts again from its beginning
            ensurePipelineSafe(ctx, c)
            val p = pipeCfg
            val maxQueue = maxOf(120_000L, p.bitrateKbps * 1000L / 8 * 20 / 100)   // ≈ 0.2 s of video: a slow link drops stale data (and resyncs on a key frame) instead of piling up delay

            if (c.mode == Mode.RTMP) {
                if (c.rtmpTargets.isEmpty()) throw IllegalStateException("Add a destination first")
                Nets.start(ctx.applicationContext)
                Thread.sleep(600)                                    // let the network list fill in
                val r = RtmpMulti(c.rtmpTargets, p.width, p.height, p.fps, p.bitrateKbps, p.audio, { Nets.choose() }, { Nets.up(it) })
                r.onNeedKeyFrame = { video?.requestKeyFrame() }
                r.start()
                rtmp = r; sink = r; tsMux = null
                streaming = true
                streamStartedMs = System.currentTimeMillis()
                video?.requestKeyFrame()
                startAbr()
                return
            }
            val s: Sink = when (c.mode) {
                Mode.TCP_SERVER -> TcpServerSink(c.port, maxQueue)
                Mode.SRT_LISTENER -> SrtSink(true, "0.0.0.0", c.port, c.srtLatencyMs, c.passphrase, c.streamId, maxQueue)
                Mode.SRT_CALLER -> { Nets.start(ctx.applicationContext); FailoverSrtSink(c.host, c.port, c.srtLatencyMs, c.passphrase, c.streamId, maxQueue) }
                Mode.SRT_BONDED -> BondedSink(ctx.applicationContext, c.host, c.port, c.srtLatencyMs, c.passphrase, c.streamId, maxQueue)
                Mode.RTMP -> throw IllegalStateException("unreachable")
            }
            var gate = false                                 // after an overflow: send nothing until the next key frame, so the PC never decodes half a picture
            var muxRef: TsMuxer? = null
            val mux = TsMuxer(p.hevc, p.audio, AudioEncoder.RATE, AudioEncoder.CHANNELS) { buf, len ->
                val k = muxRef?.keyStart ?: true
                muxRef?.keyStart = false
                if (gate) { if (k) gate = false else return@TsMuxer }
                s.offer(buf.copyOf(len))
            }
            muxRef = mux
            s.onNeedKeyFrame = { gate = true; video?.requestKeyFrame() }
            s.start()
            sink = s
            tsMux = mux
            streaming = true
            streamStartedMs = System.currentTimeMillis()
            video?.requestKeyFrame()
            startAbr()
        } catch (e: Throwable) {
            error = Diag.why(e); Diag.log("start stream failed: ${Diag.why(e)}")
            stopStream()
        }
    }

    @Synchronized
    fun stopStream() {
        streaming = false
        if (autoBackup && recording) { autoBackup = false; try { stopRecord() } catch (_: Exception) {} }
        abrThread?.interrupt(); abrThread = null
        tsMux = null
        if ((rtmp != null || sink is FailoverSrtSink) && !activityVisible) Nets.stop()
        rtmp = null
        val s = sink
        sink = null
        try { s?.stop() } catch (_: Exception) {}
        if (!recording) teardownPipeline()
        releaseControlIfIdle()
    }

    @Volatile private var bitrateOverrideKbps = 0
    /** Change the video bitrate while live (Settings). The automatic lowering still works below it. */
    fun setLiveBitrate(kbps: Int) { bitrateOverrideKbps = kbps.coerceIn(300, 50000) }

    /** Lower the bitrate when the link backs up or the phone overheats; creep back up when healthy. */
    @Volatile private var congestedUntil = 0L
    @Volatile private var congestedCap = Int.MAX_VALUE
    private fun startAbr() {
        congestedUntil = 0L; congestedCap = Int.MAX_VALUE
        val v = video ?: return
        var target = pipeCfg.bitrateKbps * 1000
        var minBps = minOf(target, maxOf(300_000, target / 6))
        var lastOv = 0
        bitrateOverrideKbps = 0
        abrThread = Thread({
            var healthy = 0
            var lastSent = -1L
            while (streaming) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                val ov = bitrateOverrideKbps
                if (ov > 0 && ov != lastOv) { lastOv = ov; target = ov * 1000; minBps = minOf(target, maxOf(300_000, target / 6)); v.setBitrate(target); v.requestKeyFrame() }
                val now = System.currentTimeMillis()
                val fr = v.framesOut
                // watchdog: if the camera stops delivering frames, restart it (the stream keeps running)
                if (fr != lastFrames) { lastFrames = fr; lastFrameChange = now }
                else if (now - lastFrameChange > 6000 && now - lastRestart > 15000) {
                    lastRestart = now
                    Diag.log("watchdog: no frames for 6 s - restarting the camera")
                    if (camera?.currentId != FileMedia.ID) camera?.let { cm -> cm.switchTo(cm.currentId, pipeCfg.fps) }
                }
                if (now - fpsMarkTime > 0) fpsValue = (fr - fpsMarkFrames) * 1000.0 / (now - fpsMarkTime)
                fpsMarkFrames = fr; fpsMarkTime = now

                if (!cfg.adaptive) continue
                val rtmp = cfg.mode == Mode.RTMP
                val sentTick = sink?.sent?.get() ?: 0L
                val sentDelta = if (lastSent >= 0 && sentTick >= lastSent) sentTick - lastSent else -1L
                lastSent = sentTick
                val hot = thermalStatus() >= 3
                val capNow = if (now < congestedUntil) congestedCap else Int.MAX_VALUE
                val probeMax = (target * 1.5).toInt().coerceAtMost(8_000_000)            // may rise a little above the setting when the link is clearly fine
                val ceiling = minOf(if (hot) (target * 0.6).toInt() else probeMax, capNow).coerceAtLeast(minBps)
                val cur = v.currentBitrate
                val pend = sink?.pendingBytes() ?: 0L
                val pendMs = pend * 8000L / maxOf(cur, 1)
                if (pendMs > (if (rtmp) 700 else 150) || cur > ceiling) {              // link can't keep up: drop fast, and don't climb back past this for a minute
                    healthy = 0
                    val nDest = if (rtmp) maxOf(1, cfg.rtmpTargets.size) else 1
                    val tput = if (sentDelta > 0) (sentDelta * 8 / nDest).toInt() else 0
                    var nb = maxOf(minBps, minOf(ceiling, (cur * 0.7).toInt()))
                    if (tput > 0) nb = maxOf(minBps, minOf(nb, (tput * 0.85).toInt()))             // what the link really carried last second
                    if (pendMs > 700 || !rtmp) { congestedCap = (cur * 0.9).toInt().coerceAtLeast(minBps); congestedUntil = now + 60_000 }
                    if (nb != cur) { v.setBitrate(nb); v.requestKeyFrame(); Diag.log("Bitrate down to ${nb / 1000} kbps (link backlog ${pendMs} ms)") }
                } else if (pendMs < (if (rtmp) 300 else 40)) {
                    val need = if (cur < target) 3 else 8                                  // back to the setting quickly, above it only after a calm stretch
                    if (++healthy >= need && cur < ceiling) {
                        val nb = minOf(ceiling, (cur * (if (cur < target) 1.15 else 1.08)).toInt())
                        v.setBitrate(nb); healthy = 0; Diag.log("Bitrate up to ${nb / 1000} kbps")
                    }
                } else healthy = 0
            }
        }, "abr").also { it.start() }
    }

    // ------------------------------------------------------------------ local recording

    @Synchronized
    fun startRecord(ctx: Context, c: StreamConfig) {
        if (recording) return
        error = null
        appCtx = ctx.applicationContext
        try {
            if (!streaming) cfg = c
            ensurePipelineSafe(ctx, c)
            val p = pipeCfg
            val r = Mp4Recorder.open(ctx.applicationContext, c.name.ifBlank { c.streamId }, p.audio,
                { video?.outputFormat }, { audio?.outputFormat })
                ?: throw IllegalStateException("Could not create the video file (check Settings > Recording storage)")
            recorder = r
            recStartedMs = System.currentTimeMillis()
            recording = true
            video?.requestKeyFrame()            // the file must start on a key frame
        } catch (e: Throwable) {
            error = Diag.why(e); Diag.log("start record failed: ${Diag.why(e)}")
            stopRecord()
        }
    }

    /** Finishes the file; streaming (if on) keeps running. */
    @Synchronized
    fun stopRecord() {
        recording = false
        val r = recorder
        recorder = null
        if (r != null) {
            val ok = try { r.close() } catch (_: Exception) { false }
            lastSaved = if (ok) r.displayName else null
        }
        if (!streaming) teardownPipeline()
        releaseControlIfIdle()
    }

    @Volatile var fileEnded = false   // the pre-recorded video ran out: the UI also closes the YouTube/Facebook broadcast
    @Synchronized
    fun stopAll() { stopRecord(); stopStream() }

    // ------------------------------------------------------------------ status

    /** Short text for the "Streaming:" line. */
    fun streamStateText(): String {
        if (!streaming) return "Stopped"
        val s = sink?.status().orEmpty()
        return if (s.isEmpty()) "Live" else "Live · $s"
    }

    fun statusText(): String {
        error?.let { return "⚠ $it" }
        return buildString {
            append(streamStateText())
            if (recording) append("\n● REC ${"%.0f".format(recordingBytes() / 1048576.0)} MB  ${recordingName() ?: ""}")
            lensError?.let { append("\n⚠ $it") }
            val c = Control.statusText()
            if (c.isNotEmpty()) append("\n$c")
        }
    }

    fun localAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { ni ->
            if (!ni.isUp || ni.isLoopback) emptyList()
            else ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { "${it.hostAddress}  (${ni.name})" }
        }
    } catch (_: Exception) { emptyList() }
}
