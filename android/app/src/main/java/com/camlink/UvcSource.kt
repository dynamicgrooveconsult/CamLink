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
                CamInfo(PREFIX + d.deviceName, "USB camera (UVC): $name", 1f, 1f,
                    listOf(1920 to 1080, 1280 to 720, 960 to 540, 640 to 480), 30)
            }
        } catch (_: Exception) { emptyList() }
    }
}

/** One USB camera feeding the GL surface through the UVC driver. Sizes are matched to what the camera really offers. */
class UvcSource(private val ctx: Context) {
    private val ui = Handler(Looper.getMainLooper())
    private var helper: ICameraHelper? = null
    private var target = ""
    private var surface: Surface? = null
    private var wantW = 1920
    private var wantH = 1080
    private var selected = false
    private var opened = false
    private var onReady: ((Int, Int) -> Unit)? = null
    private var onFail: ((String, Boolean) -> Unit)? = null

    fun start(deviceName: String, w: Int, h: Int, surf: Surface, ready: (Int, Int) -> Unit, fail: (String, Boolean) -> Unit) {
        stop()
        target = deviceName; wantW = w; wantH = h; surface = surf; onReady = ready; onFail = fail
        selected = false; opened = false
        UVCUtils.init(ctx.applicationContext)
        val hp = CameraHelper()
        helper = hp
        hp.setStateCallback(object : ICameraHelper.StateCallback {
            override fun onAttach(device: UsbDevice) { if (device.deviceName == target) select(device) }
            override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) { if (device.deviceName == target) hp.openCamera() }
            override fun onCameraOpen(device: UsbDevice) {
                if (device.deviceName != target) return
                try {
                    val sizes = hp.supportedSizeList.orEmpty()
                    val best = sizes.filter { it.width > 0 && it.height > 0 }.minByOrNull { score(it.width, it.height) }
                    if (best != null) hp.previewSize = best
                    hp.startPreview()
                    surface?.let { hp.addSurface(it, false) }
                    opened = true
                    val sz = hp.previewSize
                    onReady?.invoke(sz?.width ?: wantW, sz?.height ?: wantH)
                } catch (e: Exception) { onFail?.invoke("USB camera: ${e.message ?: e.javaClass.simpleName}", false) }
            }
            override fun onCameraClose(device: UsbDevice) {}
            override fun onDeviceClose(device: UsbDevice) {}
            override fun onDetach(device: UsbDevice) { if (device.deviceName == target) onFail?.invoke("USB camera unplugged", true) }
            override fun onCancel(device: UsbDevice) { if (device.deviceName == target) onFail?.invoke("USB access was not allowed. Tap the camera again and choose Allow.", false) }
            override fun onError(device: UsbDevice, e: CameraException) {
                onFail?.invoke(if (e.code == CameraException.CAMERA_OPEN_ERROR_BUSY) "USB camera is busy. Unplug it, plug it in again, then retry." else "USB camera could not open. Unplug and replug it.", true)
            }
        })
        // Some versions announce already-plugged devices by themselves; if not, pick it ourselves.
        ui.postDelayed({
            if (!selected && helper === hp) hp.deviceList?.firstOrNull { it.deviceName == target }?.let { select(it) }
        }, 1500)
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

    fun stop() {
        val hp = helper ?: return
        helper = null
        try { surface?.let { hp.removeSurface(it) } } catch (_: Exception) {}
        try { hp.stopPreview() } catch (_: Exception) {}
        try { hp.closeCamera() } catch (_: Exception) {}
        try { hp.release() } catch (_: Exception) {}
        opened = false; selected = false
    }
}
