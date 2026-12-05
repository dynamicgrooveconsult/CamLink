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
        // Back cameras first.
        return out.sortedBy { if (it.label.startsWith("Back")) 0 else if (it.label.startsWith("Front")) 1 else if (it.label.startsWith("USB")) 3 else 2 }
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
    /** Called when a USB camera settled on a real picture size (so the GPU stage keeps the true shape). */
    @Volatile var onSourceSize: ((Int, Int) -> Unit)? = null
    val usingUvc: Boolean get() = uvc != null

    val sensorOrientation: Int get() = if (uvc != null) 0 else chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    /** USB / HDMI-capture camera: its picture does not turn with the phone. */
    val external: Boolean get() = uvc != null || chars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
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
        if (cameraId.startsWith(UvcCatalog.PREFIX)) {
            chars = null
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

    private fun createSession(withPreview: Boolean) {
        val d = device ?: return
        val targets = ArrayList<Surface>()
        encSurface?.let { targets += it }
        if (withPreview) previewSurface?.takeIf { it.isValid }?.let { targets += it }
        try {
            val b = try { d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD) } catch (_: Exception) { d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW) }
            targets.forEach { b.addTarget(it) }
            builder = b
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                targets.map { OutputConfiguration(it) },
                { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        ready = true
                        applySettings()
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (withPreview && targets.size > 1) {
                            Log.w("CamLink", "Session with preview failed – retrying without preview")
                            createSession(false)
                        } else fail("Camera session failed (resolution/fps not supported by this camera?)")
                    }
                })
            d.createCaptureSession(cfg)
        } catch (e: Exception) {
            fail("Camera: ${e.message ?: e.javaClass.simpleName}", e is android.hardware.camera2.CameraAccessException)
        }
    }

    /** (Re)apply zoom / EV / torch / locks. Safe to call at any time. */
    fun applySettings() {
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
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        session = null; device = null; builder = null
        thread.quitSafely()
    }
}
