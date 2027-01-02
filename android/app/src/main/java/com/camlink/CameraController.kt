package com.camlink

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface

data class CamInfo(
    val id: String,
    val label: String,
    val zoomMin: Float,
    val zoomMax: Float,
    val sizes: List<Pair<Int, Int>>,
    val maxFps: Int,
)

object CameraCatalog {
    private val WANTED = listOf(3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720)

    fun list(ctx: Context): List<CamInfo> {
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val out = ArrayList<CamInfo>()
        for (id in mgr.cameraIdList) {
            val ch = try { mgr.getCameraCharacteristics(id) } catch (_: Exception) { continue }
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val ext = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
            val sizes = (map.getOutputSizes(MediaCodec::class.java)?.takeIf { it.isNotEmpty() } ?: map.getOutputSizes(android.graphics.SurfaceTexture::class.java))
                ?.map { it.width to it.height }?.toSet() ?: continue
            var usable = WANTED.filter { it in sizes }
            if (usable.isEmpty() && ext) {
                // USB / HDMI cameras report their own sizes (often 1080p, 720p, 640x480): adapt to whatever they offer, best first.
                usable = sizes.filter { it.first >= 640 && it.second >= 360 }
                    .sortedWith(compareBy({ if (it.first * 9 == it.second * 16) 0 else 1 }, { -it.first * it.second })).take(6)
            }
            if (usable.isEmpty()) continue
            val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "Back"
                CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                else -> "External"
            }
            val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            var zMin = 1f; var zMax = 1f
            if (Build.VERSION.SDK_INT >= 30) {
                ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { zMin = it.lower; zMax = it.upper }
            } else {
                zMax = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            }
            val maxFps = (ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.maxOfOrNull { it.upper } ?: 30)
            val label = (if (ext) "External (USB/HDMI) #$id" else "$facing #$id") + (focal?.let { "  (${"%.1f".format(it)} mm)" } ?: "") +
                "  zoom ${"%.1f".format(zMin)}–${"%.0f".format(zMax)}x"
            out += CamInfo(id, label, zMin, zMax, usable, maxFps)
        }
        out += UvcCatalog.list(ctx)
        out += CamInfo(FileMedia.ID, "Pre-recorded video (play as live)", 1f, 4f, listOf(1920 to 1080, 1280 to 720), 30)
        // Back cameras first.
        return out.sortedBy { if (it.label.startsWith("Back")) 0 else if (it.label.startsWith("Front")) 1 else if (it.label.startsWith("USB")) 3 else if (it.label.startsWith("Pre-recorded")) 4 else 2 }
    }
}

/** Camera2 wrapper: one capture session feeding the encoder surface (+ optional preview). */
class CameraController(private val ctx: Context) {
    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camlink-cam").also { it.start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var builder: CaptureRequest.Builder? = null
    private var chars: CameraCharacteristics? = null

    private var encSurface: Surface? = null
    private var previewSurface: Surface? = null
    private var fpsRange: Range<Int> = Range(30, 30)
    private var onError: ((String, Boolean) -> Unit)? = null

    private var uvc: UvcSource? = null
    private var file: FileSource? = null
    /** Called when a pre-recorded video (not looping) has played to its end. */
    @Volatile var onFileEnded: (() -> Unit)? = null
    fun restartFile() { if (currentId == FileMedia.ID) encSurface?.let { startFileSource(it) } }
    private fun startFileSource(surf: Surface) {
        file?.stop()
        val sp = ctx.getSharedPreferences("camlink", Context.MODE_PRIVATE)
        val uri = sp.getString("fileVideoUri", null)
        if (uri.isNullOrBlank()) { fail("Choose a video file first (Settings > Video)"); return }
        val f = FileSource(ctx); file = f
        f.start(android.net.Uri.parse(uri), sp.getBoolean("fileLoop", false), surf,
            { sw, sh -> ready = true; onSourceSize?.invoke(sw, sh) },
            { m -> fail(m) }, { onFileEnded?.invoke() })
    }
    /** Called when a USB camera settled on a real picture size (so the GPU stage keeps the true shape). */
    @Volatile var onSourceSize: ((Int, Int) -> Unit)? = null
    val usingUvc: Boolean get() = uvc != null || file != null

    val sensorOrientation: Int get() = if (file != null) (file?.rotation ?: 0) else if (uvc != null) 0 else chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    /** USB / HDMI-capture camera: its picture does not turn with the phone. */
    val external: Boolean get() = uvc != null || file != null || chars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
    val frontFacing: Boolean get() = chars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT

    @Volatile var zoom = 1f
    @Volatile var ev = 0
    @Volatile var evNorm = 0.5f
    @Volatile var currentId = ""
    @Volatile var torch = false
    @Volatile var lockExposureFocus = false
    @Volatile var focusManual = false
    @Volatile var focusNorm = 0f                       // 0 = far away (infinity) ... 1 = nearest
    @Volatile var awbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO
    fun minFocusDistance(): Float = chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    /** Size the stream was asked for (the USB camera tries to match it). */
    @Volatile var encoderSizeHint: Pair<Int, Int> = 1920 to 1080
    @Volatile var ready = false
    @Volatile var failMsg: String? = null

    /** [transient] = the camera was busy / went away (try again); false = this size or setting really is refused. */
    @Volatile var failTransient = false
    private fun fail(m: String, transient: Boolean = false) { failTransient = transient; failMsg = m; onError?.invoke(m, transient) }

    @SuppressLint("MissingPermission")
    fun open(cameraId: String, fps: Int, encoderSurface: Surface, preview: Surface?, onError: (String, Boolean) -> Unit) {
        this.onError = onError
        ready = false; failMsg = null
        currentId = cameraId
        encSurface = encoderSurface
        previewSurface = preview
        uvc?.stop(); uvc = null
        file?.stop(); file = null
        tierFloor = 0
        if (cameraId == FileMedia.ID) {
            chars = null
            zoom = 1f; onDigitalZoom?.invoke(1f)
            startFileSource(encoderSurface)
            return
        }
        if (cameraId.startsWith(UvcCatalog.PREFIX)) {
            chars = null
            zoom = 1f; onDigitalZoom?.invoke(1f)
            val u = UvcSource(ctx); uvc = u
            val w = (encoderSizeHint.first); val h = encoderSizeHint.second
            u.start(cameraId.removePrefix(UvcCatalog.PREFIX), w, h, encoderSurface,
                { sw, sh -> ready = true; onSourceSize?.invoke(sw, sh) },
                { m, tr -> fail(m, tr) })
            return
        }
        val ch = mgr.getCameraCharacteristics(cameraId)
        chars = ch
        val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: arrayOf(Range(30, 30))
        fpsRange = ranges.filter { it.upper >= fps }
            .minWithOrNull(compareBy<Range<Int>>({ if (it.lower == fps && it.upper == fps) 0 else 1 }, { it.upper - fps }, { -it.lower }))
            ?: ranges.maxByOrNull { it.upper }!!
        mgr.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { device = d; createSession(true) }
            override fun onDisconnected(d: CameraDevice) { d.close(); this@CameraController.fail("Camera disconnected", true) }
            override fun onError(d: CameraDevice, error: Int) { d.close(); this@CameraController.fail("Camera error $error (camera busy or unavailable)", true) }
        }, handler)
    }

    // ---- still photos: a full-resolution JPEG (and optionally RAW) stream sits next to the video stream
    class StillResult(val jpeg: ByteArray?, val dng: ByteArray?, val width: Int, val height: Int)
    /** 0 = no still stream, 1 = JPEG, 2 = JPEG + RAW. Set before the camera opens. */
    @Volatile var stillWanted = 1
    @Volatile var stillReady = false
    @Volatile var rawReady = false
    /** Lowest tier that worked on this phone: 0 = all, 1 = no RAW, 2 = no still stream. */
    private var tierFloor = 0
    private var jpegReader: android.media.ImageReader? = null
    private var rawReader: android.media.ImageReader? = null
    private var stillW = 0
    private var stillH = 0
    private var stillCb: ((StillResult?, String?) -> Unit)? = null
    private var stillJpeg: ByteArray? = null
    private var stillRawImg: android.media.Image? = null
    private var stillResult: android.hardware.camera2.TotalCaptureResult? = null
    private var stillWantRaw = false
    private var stillExif = 1

    private fun closeReaders() {
        try { jpegReader?.close() } catch (_: Exception) {}
        try { rawReader?.close() } catch (_: Exception) {}
        jpegReader = null; rawReader = null; stillReady = false; rawReady = false
    }

    private fun makeReaders(tier: Int) {
        closeReaders()
        val ch = chars ?: return
        if (stillWanted <= 0 || tier >= 2) return
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val js = map.getOutputSizes(android.graphics.ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height } ?: return
        stillW = js.width; stillH = js.height
        val jr = android.media.ImageReader.newInstance(js.width, js.height, android.graphics.ImageFormat.JPEG, 2)
        jr.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                synchronized(this) { if (stillCb != null) { stillJpeg = bytes; stillMaybeDone() } }
            } finally { img.close() }
        }, handler)
        jpegReader = jr
        val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        if (stillWanted >= 2 && tier == 0 && caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
            val rs = map.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
            if (rs != null) {
                val rr = android.media.ImageReader.newInstance(rs.width, rs.height, android.graphics.ImageFormat.RAW_SENSOR, 2)
                rr.setOnImageAvailableListener({ r ->
                    val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    synchronized(this) { if (stillCb != null && stillWantRaw && stillRawImg == null) { stillRawImg = img; stillMaybeDone() } else img.close() }
                }, handler)
                rawReader = rr
            }
        }
    }

    @Synchronized private fun stillMaybeDone() {
        val cb = stillCb ?: return
        val jpeg = stillJpeg ?: return
        if (stillWantRaw && (stillRawImg == null || stillResult == null)) return
        var dng: ByteArray? = null
        if (stillWantRaw) {
            try {
                val bos = java.io.ByteArrayOutputStream()
                val d = android.hardware.camera2.DngCreator(chars!!, stillResult!!)
                d.setOrientation(stillExif)
                d.writeImage(bos, stillRawImg!!)
                d.close()
                dng = bos.toByteArray()
            } catch (e: Exception) { Diag.log("RAW (DNG) failed: ${e.message}") }
            try { stillRawImg?.close() } catch (_: Exception) {}
        }
        stillCb = null; stillJpeg = null; stillRawImg = null; stillResult = null
        cb(StillResult(jpeg, dng, stillW, stillH), null)
    }

    /** Full-quality still while the video keeps running. [jpegOrientation] = degrees clockwise to turn the picture upright. */
    @Synchronized fun takeStill(wantRaw: Boolean, jpegOrientation: Int, done: (StillResult?, String?) -> Unit) {
        val d = device; val s = session; val jr = jpegReader; val ch = chars
        if (d == null || s == null || jr == null || ch == null || !stillReady) { done(null, "Photo stream is not available"); return }
        if (stillCb != null) { done(null, "A photo is already being taken"); return }
        try {
            val rr = if (wantRaw) rawReader else null
            stillWantRaw = rr != null
            stillExif = when (jpegOrientation) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 }
            stillJpeg = null; stillRawImg = null; stillResult = null
            stillCb = done
            val rb = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            rb.addTarget(jr.surface); if (rr != null) rb.addTarget(rr.surface)
            rb.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            rb.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            rb.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            val af = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            if (focusManual && af.contains(CaptureRequest.CONTROL_AF_MODE_OFF)) {
                rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                rb.set(CaptureRequest.LENS_FOCUS_DISTANCE, minFocusDistance() * focusNorm)
            } else if (af.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            val awbs = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            if (awbs.contains(awbMode)) rb.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
            rb.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
            val nr = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            if (nr.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)) rb.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            val ed = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
            if (ed.contains(CaptureRequest.EDGE_MODE_HIGH_QUALITY)) rb.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            if (Build.VERSION.SDK_INT >= 30) rb.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            s.capture(rb.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(sess: CameraCaptureSession, req: CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) {
                    synchronized(this@CameraController) { stillResult = result; stillMaybeDone() }
                }
                override fun onCaptureFailed(sess: CameraCaptureSession, req: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                    val cb = synchronized(this@CameraController) { val c = stillCb; stillCb = null; c }
                    cb?.invoke(null, "The camera could not take the photo")
                }
            }, handler)
        } catch (e: Exception) {
            val cb = stillCb; stillCb = null
            cb?.invoke(null, e.message ?: "Photo failed")
        }
    }

    private fun createSession(withPreview: Boolean, tier: Int = tierFloor) {
        val d = device ?: return
        val targets = ArrayList<Surface>()
        encSurface?.let { targets += it }
        if (withPreview) previewSurface?.takeIf { it.isValid }?.let { targets += it }
        try {
            makeReaders(tier)
            val extras = ArrayList<Surface>()
            jpegReader?.let { extras += it.surface }
            rawReader?.let { extras += it.surface }
            val b = try { d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD) } catch (_: Exception) { d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW) }
            targets.forEach { b.addTarget(it) }
            builder = b
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                (targets + extras).map { OutputConfiguration(it) },
                { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        stillReady = jpegReader != null
                        rawReady = rawReader != null
                        ready = true
                        applySettings()
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (tier < 2 && extras.isNotEmpty()) {          // this phone cannot do video + full-size photos together: step down
                            val next = if (rawReader != null) 1 else 2
                            Log.w("CamLink", "Session with photo stream failed - retrying at tier $next")
                            tierFloor = next
                            createSession(withPreview, next)
                        } else if (withPreview && targets.size > 1) {
                            Log.w("CamLink", "Session with preview failed – retrying without preview")
                            createSession(false, 2)
                        } else fail("Camera session failed (resolution/fps not supported by this camera?)")
                    }
                })
            d.createCaptureSession(cfg)
        } catch (e: Exception) {
            fail("Camera: ${e.message ?: e.javaClass.simpleName}", e is android.hardware.camera2.CameraAccessException)
        }
    }

    /** (Re)apply zoom / EV / torch / locks. Safe to call at any time. */
    /** USB cameras: zoom is done on the GPU (see GlRotator.digitalZoom). */
    @Volatile var onDigitalZoom: ((Float) -> Unit)? = null

    fun applySettings() {
        if (uvc != null || file != null) { onDigitalZoom?.invoke(zoom); return }
        val b = builder ?: return
        val s = session ?: return
        val ch = chars ?: return
        try {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            val afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            if (afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            val ois = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
            if (ois.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON))
                b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            val minFocus = minFocusDistance()
            if (focusManual && minFocus > 0f && (ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()).contains(CaptureRequest.CONTROL_AF_MODE_OFF)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, minFocus * focusNorm)
            }
            val awbs = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            if (awbs.contains(awbMode)) b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
            b.set(CaptureRequest.CONTROL_AE_LOCK, lockExposureFocus)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, lockExposureFocus)
            b.set(CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
            Log.w("CamLink", "applySettings: ${e.message}")
        }
    }

    /** exposure compensation from a 0..1 slider position, using THIS camera's range */
    fun applyEvNorm(n: Float) {
        evNorm = n.coerceIn(0f, 1f)
        val (lo, hi) = evRange()
        ev = lo + ((hi - lo) * evNorm).toInt()
    }

    /** Hot-swap to another lens while the encoder keeps running (brief black frame). */
    fun switchTo(cameraId: String, fps: Int) {
        val enc = encSurface ?: return
        val prev = previewSurface
        val err = onError ?: return
        try { uvc?.stop() } catch (_: Exception) {}
        uvc = null
        try { file?.stop() } catch (_: Exception) {}
        file = null
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        session = null; device = null; builder = null
        zoom = 1f
        focusManual = false
        handler.postDelayed({
            try {
                open(cameraId, fps, enc, prev, err)
                applyEvNorm(evNorm)
            } catch (e: Exception) { err("Lens switch failed: ${e.message}", false) }
        }, 250)
    }

    fun evRange(): Pair<Int, Int> {
        val r = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        return (r?.lower ?: 0) to (r?.upper ?: 0)
    }

    fun evStep(): Float =
        chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.33f

    /** Preview surface appeared / disappeared (activity visible or not). */
    fun setPreview(s: Surface?) {
        previewSurface = s
        if (device == null) return
        try { session?.close() } catch (_: Exception) {}
        session = null
        createSession(s != null)
    }

    fun close() {
        try { uvc?.stop() } catch (_: Exception) {}
        uvc = null
        try { file?.stop() } catch (_: Exception) {}
        file = null
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        session = null; device = null; builder = null
        closeReaders()
        thread.quitSafely()
    }
}
