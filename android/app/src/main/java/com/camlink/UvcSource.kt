package com.camlink

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.utils.UVCUtils
import kotlin.math.abs

/** Lists plugged-in USB video (UVC) devices: webcams, camcorders, HDMI capture cards. */
object UvcCatalog {
    const val PREFIX = "uvc:"

    fun isUvc(d: UsbDevice): Boolean {
        if (d.deviceClass == UsbConstants.USB_CLASS_VIDEO) return true
        for (i in 0 until d.interfaceCount) if (d.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) return true
        return false
    }

    fun list(ctx: Context): List<CamInfo> {
        val um = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
        return try {
            um.deviceList.values.filter { isUvc(it) }.map { d ->
                val name = (d.productName ?: "USB camera").trim()
                CamInfo(PREFIX + d.deviceName, "USB camera (UVC): $name", 1f, 4f,
                    listOf(1920 to 1080, 1280 to 720, 960 to 540, 640 to 480), 30)
            }
        } catch (_: Exception) { emptyList() }
    }
}

/** One USB camera feeding the GL surface through the UVC driver. Sizes are matched to what the camera really offers.
 *  Opening is retried by itself (a camera that is still closing, a slow permission, a late announcement) before an error is shown. */
class UvcSource(private val ctx: Context) {
    private val ui = Handler(Looper.getMainLooper())
    private var helper: ICameraHelper? = null
    private var target = ""
    private var surface: Surface? = null
    private var wantW = 1920
    private var wantH = 1080
    private var selected = false
    private var opened = false
    private var denied = false
    private var attempts = 0
    private var gen = 0
    private var onReady: ((Int, Int) -> Unit)? = null
    private var onFail: ((String, Boolean) -> Unit)? = null

    fun start(deviceName: String, w: Int, h: Int, surf: Surface, ready: (Int, Int) -> Unit, fail: (String, Boolean) -> Unit) {
        stop()
        target = deviceName; wantW = w; wantH = h; surface = surf; onReady = ready; onFail = fail
        attempts = 0; denied = false
        launch()
    }

    private fun launch() {
        selected = false; opened = false
        val my = ++gen
        UVCUtils.init(ctx.applicationContext)
        val hp = CameraHelper()
        helper = hp
        fun live() = my == gen && helper === hp
        hp.setStateCallback(object : ICameraHelper.StateCallback {
            override fun onAttach(device: UsbDevice) { if (live() && device.deviceName == target) select(device) }
            override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) { if (live() && device.deviceName == target) hp.openCamera() }
            override fun onCameraOpen(device: UsbDevice) {
                if (!live() || device.deviceName != target) return
                try {
                    val sizes = hp.supportedSizeList.orEmpty()
                    val best = sizes.filter { it.width > 0 && it.height > 0 }.minByOrNull { score(it.width, it.height) }
                    if (best != null) hp.previewSize = best
                    hp.startPreview()
                    surface?.let { hp.addSurface(it, false) }
                    opened = true
                    val sz = hp.previewSize
                    onReady?.invoke(sz?.width ?: wantW, sz?.height ?: wantH)
                } catch (e: Exception) { retryOrFail("USB camera: ${e.message ?: e.javaClass.simpleName}", false) }
            }
            override fun onCameraClose(device: UsbDevice) {}
            override fun onDeviceClose(device: UsbDevice) {}
            override fun onDetach(device: UsbDevice) { if (live() && device.deviceName == target) { opened = false; onFail?.invoke("USB camera unplugged", true) } }
            override fun onCancel(device: UsbDevice) {
                if (live() && device.deviceName == target) { denied = true; onFail?.invoke("USB access was not allowed. Tap the camera again and choose Allow.", false) }
            }
            override fun onError(device: UsbDevice, e: CameraException) {
                if (!live()) return
                retryOrFail(if (e.code == CameraException.CAMERA_OPEN_ERROR_BUSY) "USB camera is busy. Unplug it, plug it in again, then retry." else "USB camera could not open. Unplug and replug it.", true)
            }
        })
        // If the driver does not announce the plugged-in camera by itself, pick it ourselves (straight from Android's USB list first).
        ui.postDelayed({
            if (live() && !selected) {
                val d = try { (ctx.getSystemService(Context.USB_SERVICE) as UsbManager).deviceList[target] } catch (_: Exception) { null }
                    ?: hp.deviceList?.firstOrNull { it.deviceName == target }
                if (d != null) select(d)
            }
        }, 800)
        // Nothing came up in time: close everything and try again.
        ui.postDelayed({ if (live() && !opened && !denied) retryOrFail("USB camera did not start. Unplug it, plug it in again, then retry.", true) }, 7000)
    }

    private fun retryOrFail(msg: String, transient: Boolean) {
        if (attempts < 2 && !opened && !denied) {
            attempts++
            teardown()
            val my = gen
            ui.postDelayed({ if (my == gen && helper == null) launch() }, 1200)
        } else onFail?.invoke(msg, transient)
    }

    private fun select(d: UsbDevice) {
        if (selected) return
        selected = true
        helper?.selectDevice(d)
    }

    /** Nearest size to what was asked: same shape first (so nothing is stretched), then closest in pixels. */
    private fun score(w: Int, h: Int): Double {
        val shape = abs(w.toDouble() / h - wantW.toDouble() / wantH)
        val px = abs(w * h - wantW * wantH).toDouble() / (wantW * wantH)
        return shape * 10 + px
    }

    private fun teardown() {
        val hp = helper ?: return
        helper = null
        try { surface?.let { hp.removeSurface(it) } } catch (_: Exception) {}
        try { hp.stopPreview() } catch (_: Exception) {}
        try { hp.closeCamera() } catch (_: Exception) {}
        try { hp.release() } catch (_: Exception) {}
        opened = false; selected = false
    }

    fun stop() { gen++; teardown() }
}
