package com.camlink

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.graphics.Bitmap
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch

/**
 * Camera -> GPU -> encoder. The camera always delivers frames in the sensor's own orientation, so a picture
 * taken with the phone held "the other way" arrives upside down. This step rotates every frame upright
 * (by [angleProvider] degrees clockwise) before it reaches the encoder. For 90/270 the picture is
 * shrunk to fit inside the same frame size (black side bars), so the stream resolution never changes.
 */
class GlRotator(
    width0: Int,
    height0: Int,
    private val angleProvider: () -> Int,
) {
    /** How a picture is fitted into an output: [EXACT]/[COVER] fill it (cropping), [CONTAIN] shows everything with bars. */
    enum class Fit {
        COVER, CONTAIN,
        /** Fill the output when the picture is landscape, show the whole picture when it is portrait. */
        SMART
    }

    @Volatile private var width = width0
    /** Digital zoom (1 = none) for USB cameras, which have no zoom control of their own. */
    @Volatile var digitalZoom = 1f
    @Volatile private var height = height0
    /** A camera that delivers a different size than asked for (USB cameras): keep the true picture shape. */
    fun setSourceSize(w: Int, h: Int) { if (w > 0 && h > 0) { width = w; height = h } }

    private class Output(val key: String, val surface: Surface, val fit: Fit, val timestamps: Boolean, val angle: (() -> Int)?) {
        var egl: EGLSurface = EGL14.EGL_NO_SURFACE
    }
    private val outputs = java.util.concurrent.CopyOnWriteArrayList<Output>()
    private var eglConfig: EGLConfig? = null
    private var idleSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val sizeBuf = IntArray(1)

    private val thread = HandlerThread("camlink-gl").also { it.start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var texId = 0
    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uMvp = 0
    private var uTexMat = 0
    private var texture: SurfaceTexture? = null
    private val chroma = ChromaPipeline()
    private val aiMask = AiMask()
    @Volatile private var released = false

    /** Give this to the camera session instead of the encoder surface. */
    var cameraSurface: Surface? = null
        private set

    private val texMat = FloatArray(16)

    // ---- second camera (camera mixer): an extra input that is blended over / instead of the main camera
    private var texIdB = 0
    private var textureB: SurfaceTexture? = null
    private var surfaceB: Surface? = null
    private val texMatB = FloatArray(16)
    @Volatile private var bPending = false
    @Volatile private var bHas = false
    @Volatile private var widthB = 1280
    @Volatile private var heightB = 720
    /** 0 = only camera 1 (main), 1 = only camera 2, in between = blend. */
    @Volatile var mixB = 0f
    /** How much to turn camera 2's picture for the output with this key (set by the engine). */
    @Volatile var angleProviderB: ((String) -> Int)? = null
    /** Average time to draw one frame, in ms (the mixer switches its small preview off when the GPU is busy). */
    @Volatile var drawMsAvg = 0f
    fun setSourceSizeB(w: Int, h: Int) { if (w > 0 && h > 0) { widthB = w; heightB = h } }
    fun secondActive() = textureB != null && bHas

    /** Creates the input for camera 2 and returns the surface the camera must draw into. */
    fun enableSecond(w: Int, h: Int): Surface? {
        if (released) return null
        val latch = CountDownLatch(1)
        var out: Surface? = null
        handler.post {
            try {
                disableNow()
                widthB = w; heightB = h; bHas = false; bPending = false
                val t = IntArray(1)
                GLES20.glGenTextures(1, t, 0)
                texIdB = t[0]
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIdB)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                val st = SurfaceTexture(texIdB)
                st.setDefaultBufferSize(w, h)
                st.setOnFrameAvailableListener({ bPending = true }, handler)
                textureB = st
                surfaceB = Surface(st)
                out = surfaceB
            } catch (e: Throwable) { Log.w("CamLink", "enableSecond: ${e.message}") }
            latch.countDown()
        }
        latch.await(2000, java.util.concurrent.TimeUnit.MILLISECONDS)
        return out
    }

    fun disableSecond() {
        if (released) return
        val latch = CountDownLatch(1)
        handler.post { try { disableNow() } catch (_: Exception) {}; latch.countDown() }
        latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun disableNow() {
        mixB = 0f; bHas = false; bPending = false
        try { surfaceB?.release() } catch (_: Exception) {}
        try { textureB?.release() } catch (_: Exception) {}
        surfaceB = null; textureB = null
        if (texIdB != 0) { try { GLES20.glDeleteTextures(1, intArrayOf(texIdB), 0) } catch (_: Exception) {}; texIdB = 0 }
    }

    private fun drawSecond(o: Output, sw: Int, sh: Int, mix: Float) {
        val texRotB = textureRotation(texMatB)
        val totalB = (((angleProviderB?.invoke(o.key) ?: 0) % 360) + 360) % 360
        val extra = (totalB - texRotB + 360) % 360
        val lw = if (texRotB % 180 == 0) widthB else heightB
        val lh = if (texRotB % 180 == 0) heightB else widthB
        val rw = if (extra % 180 == 0) lw else lh
        val rh = if (extra % 180 == 0) lh else lw
        val kx = sw.toFloat() / rw
        val ky = sh.toFloat() / rh
        val cover = o.fit == Fit.COVER || (o.fit == Fit.SMART && rw >= rh)
        val k = if (cover) maxOf(kx, ky) else minOf(kx, ky)
        Matrix.orthoM(proj, 0, -sw / (2f * k), sw / (2f * k), -sh / (2f * k), sh / (2f * k), -1f, 1f)
        Matrix.setIdentityM(model, 0)
        Matrix.rotateM(model, 0, -extra.toFloat(), 0f, 0f, 1f)
        Matrix.scaleM(model, 0, lw.toFloat(), lh.toFloat(), 1f)
        Matrix.multiplyMM(mvp, 0, proj, 0, model, 0)
        if (mix >= 0.999f) { GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT) }   // camera 2 alone: nothing of camera 1 may show in the bars
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIdB)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uTexMat, 1, false, texMatB, 0)
        val blend = mix < 0.999f
        if (blend) { GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendColor(0f, 0f, 0f, mix); GLES20.glBlendFunc(GLES20.GL_CONSTANT_ALPHA, GLES20.GL_ONE_MINUS_CONSTANT_ALPHA) }
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 8, quadTex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
        if (blend) GLES20.glDisable(GLES20.GL_BLEND)
    }
    private val proj = FloatArray(16)
    private val model = FloatArray(16)
    private val mvp = FloatArray(16)

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-0.5f, -0.5f, 0.5f, -0.5f, -0.5f, 0.5f, 0.5f, 0.5f)); position(0)
    }
    private val quadTex: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0)
    }

    fun start() {
        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        handler.post {
            try { setup() } catch (t: Throwable) { failure = t } finally { latch.countDown() }
        }
        latch.await()
        failure?.let { throw IllegalStateException("GPU setup failed: ${it.message}", it) }
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, num, 0) && num[0] > 0) { "eglChooseConfig" }
        val ctxAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglConfig = configs[0]
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
        // A tiny off-screen surface keeps the GL context usable while no output is attached.
        idleSurface = EGL14.eglCreatePbufferSurface(display, configs[0],
            intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context)) { "eglMakeCurrent" }

        program = buildProgram(VERTEX, FRAGMENT)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uMvp = GLES20.glGetUniformLocation(program, "uMvp")
        uTexMat = GLES20.glGetUniformLocation(program, "uTexMat")

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(texId)
        st.setDefaultBufferSize(width, height)
        st.setOnFrameAvailableListener({ drawFrame() }, handler)
        texture = st
        cameraSurface = Surface(st)
    }

    /** Attach a surface (encoder, preview, ...) that receives every frame. Safe to call at any time. */
    fun addOutput(key: String, surface: Surface, fit: Fit, timestamps: Boolean, angle: (() -> Int)? = null) {
        if (released) return
        val latch = CountDownLatch(1)
        handler.post {
            try {
                removeNow(key)
                val o = Output(key, surface, fit, timestamps, angle)
                o.egl = EGL14.eglCreateWindowSurface(display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
                if (o.egl != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(display, o.egl, o.egl, context)
                    EGL14.eglSwapInterval(display, 0)          // never wait for the screen refresh
                    EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context)
                    outputs.add(o)
                }
            } catch (e: Exception) { Log.w("CamLink", "addOutput $key: ${e.message}") }
            latch.countDown()
        }
        latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Detach an output. Blocks briefly so the surface can be released safely afterwards. */
    fun removeOutput(key: String) {
        if (released) return
        val latch = CountDownLatch(1)
        handler.post { try { removeNow(key) } catch (_: Exception) {}; latch.countDown() }
        latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun removeNow(key: String) {
        for (o in outputs) if (o.key == key) {
            outputs.remove(o)
            try { EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context) } catch (_: Exception) {}
            try { EGL14.eglDestroySurface(display, o.egl) } catch (_: Exception) {}
        }
    }

    private fun drawFrame() {
        if (released) return
        val st = texture ?: return
        try {
            val t0 = System.nanoTime()
            st.updateTexImage()          // always consume the frame, even when nothing is attached
            val stB = textureB
            if (stB != null && bPending) { bPending = false; try { stB.updateTexImage(); stB.getTransformMatrix(texMatB); bHas = true } catch (_: Exception) {} }
            if (outputs.isEmpty()) return
            st.getTransformMatrix(texMat)
            // Many cameras hand over frames whose transform matrix already contains the sensor rotation. Read
            // that rotation out of the matrix so we only add what is still missing, and so the picture keeps
            // its true proportions (otherwise a portrait picture gets squeezed into the landscape frame).
            val texRot = textureRotation()
            if (Chroma.enabled && Chroma.ai && chroma.ready()) { try { aiCapture(texRot) } catch (e: Throwable) { Log.w("CamLink", "AI capture: ${e.message}") } } else aiMask.idle()
            for (o in outputs) {
                if (!EGL14.eglQuerySurface(display, o.egl, EGL14.EGL_WIDTH, sizeBuf, 0)) continue
                val sw = sizeBuf[0]
                if (!EGL14.eglQuerySurface(display, o.egl, EGL14.EGL_HEIGHT, sizeBuf, 0)) continue
                val sh = sizeBuf[0]
                if (sw <= 0 || sh <= 0) continue
                if (o.key == "mixpv" && (textureB == null || !bHas || drawMsAvg > 22f)) continue
                if (!EGL14.eglMakeCurrent(display, o.egl, o.egl, context)) continue
                // Every output has its own "turn this much to be upright" (stream: how the phone is held; screen: how the screen is turned).
                val total = (((o.angle ?: angleProvider)() % 360) + 360) % 360
                val extra = (total - texRot + 360) % 360
                val lw = if (texRot % 180 == 0) width else height      // size of the picture after the matrix rotation
                val lh = if (texRot % 180 == 0) height else width
                val rw = if (extra % 180 == 0) lw else lh              // size after our own rotation
                val rh = if (extra % 180 == 0) lh else lw
                // Scale the (rotated) picture to the output: COVER fills it, CONTAIN shows all of it. The encoder
                // output has the same shape as the picture, so for it both are identical and nothing is cropped.
                val kx = sw.toFloat() / rw
                val ky = sh.toFloat() / rh
                val cover = o.fit == Fit.COVER || (o.fit == Fit.SMART && rw >= rh)
                val k = if (cover) maxOf(kx, ky) else minOf(kx, ky)
                Matrix.orthoM(proj, 0, -sw / (2f * k), sw / (2f * k), -sh / (2f * k), sh / (2f * k), -1f, 1f)
                Matrix.setIdentityM(model, 0)
                Matrix.rotateM(model, 0, -extra.toFloat(), 0f, 0f, 1f)     // clockwise
                Matrix.scaleM(model, 0, lw * digitalZoom, lh * digitalZoom, 1f)
                Matrix.multiplyMM(mvp, 0, proj, 0, model, 0)

                GLES20.glViewport(0, 0, sw, sh)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                // Green screen: background first, then the camera with the screen colour made see-through.
                val key = Chroma.enabled && chroma.ready()
                if (key) {
                    chroma.drawBackground(sw, sh)
                    if (Chroma.bgMode == 3) {       // blurred real background
                        GLES20.glUseProgram(chroma.blurProg)
                        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
                        GLES20.glUniformMatrix4fv(chroma.bMvp, 1, false, mvp, 0); GLES20.glUniformMatrix4fv(chroma.bTexMat, 1, false, texMat, 0)
                        chroma.setBlurUniforms()
                        GLES20.glEnableVertexAttribArray(chroma.bPos); GLES20.glVertexAttribPointer(chroma.bPos, 2, GLES20.GL_FLOAT, false, 8, quad)
                        GLES20.glEnableVertexAttribArray(chroma.bTex); GLES20.glVertexAttribPointer(chroma.bTex, 2, GLES20.GL_FLOAT, false, 8, quadTex)
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GLES20.glDisableVertexAttribArray(chroma.bPos); GLES20.glDisableVertexAttribArray(chroma.bTex)
                    }
                    GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                } else chroma.idleVideo()
                val pPos = if (key) chroma.kPos else aPos
                val pTex = if (key) chroma.kTex else aTex
                GLES20.glUseProgram(if (key) chroma.keyProg else program)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
                GLES20.glUniformMatrix4fv(if (key) chroma.kMvp else uMvp, 1, false, mvp, 0)
                GLES20.glUniformMatrix4fv(if (key) chroma.kTexMat else uTexMat, 1, false, texMat, 0)
                if (key) {
                    if (Chroma.ai) { GLES20.glActiveTexture(GLES20.GL_TEXTURE1); aiMask.bind(); GLES20.glActiveTexture(GLES20.GL_TEXTURE0) }
                    chroma.setKeyUniforms(extra, Chroma.ai)
                }
                GLES20.glEnableVertexAttribArray(pPos)
                GLES20.glVertexAttribPointer(pPos, 2, GLES20.GL_FLOAT, false, 8, quad)
                GLES20.glEnableVertexAttribArray(pTex)
                GLES20.glVertexAttribPointer(pTex, 2, GLES20.GL_FLOAT, false, 8, quadTex)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisableVertexAttribArray(pPos)
                GLES20.glDisableVertexAttribArray(pTex)
                if (key) GLES20.glDisable(GLES20.GL_BLEND)
                val mixLocal = if (o.key == "mixpv") 1f else mixB
                if (textureB != null && bHas && mixLocal > 0.001f) drawSecond(o, sw, sh, mixLocal)
                if (o.key != "snap" && o.key != "mixpv") drawOverlays(sw, sh)       // photos are clean: no ticker / banner / logo
                if (o.timestamps) EGLExt.eglPresentationTimeANDROID(display, o.egl, st.timestamp)
                EGL14.eglSwapBuffers(display, o.egl)
            }
            EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context)
            drawMsAvg = drawMsAvg * 0.9f + ((System.nanoTime() - t0) / 1_000_000f) * 0.1f
        } catch (e: Exception) {
            Log.w("CamLink", "GL frame: ${e.message}")
        }
    }

    /** Draw a small upright copy of the camera picture and give it to the AI model (see AiMask). */
    private fun aiCapture(texRot: Int) {
        if (!aiMask.wantFrame()) return
        val total = (((angleProvider() % 360) + 360) % 360)
        val extra = (total - texRot + 360) % 360
        val lw = if (texRot % 180 == 0) width else height
        val lh = if (texRot % 180 == 0) height else width
        val rw = if (extra % 180 == 0) lw else lh
        val rh = if (extra % 180 == 0) lh else lw
        val s = 480f / maxOf(rw, rh)
        val fw = (rw * s).toInt().coerceAtLeast(64); val fh = (rh * s).toInt().coerceAtLeast(64)
        aiMask.begin(fw, fh)
        GLES20.glViewport(0, 0, fw, fh)
        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        Matrix.orthoM(proj, 0, -0.5f, 0.5f, -0.5f, 0.5f, -1f, 1f)
        Matrix.setIdentityM(model, 0)
        Matrix.rotateM(model, 0, -extra.toFloat(), 0f, 0f, 1f)
        Matrix.multiplyMM(mvp, 0, proj, 0, model, 0)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uTexMat, 1, false, texMat, 0)
        GLES20.glEnableVertexAttribArray(aPos); GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glEnableVertexAttribArray(aTex); GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 8, quadTex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos); GLES20.glDisableVertexAttribArray(aTex)
        aiMask.finish()
    }

    // ------------------------------------------------------------ on-screen graphics (logo, lower third, ticker)
    private var ovProgram = 0
    private var ovAPos = 0
    private var ovATex = 0
    private var ovSampler = 0
    private var ovAlpha = 0
    private val ovTex = HashMap<Overlay, Int>()
    private var ovLast: List<Overlay> = emptyList()
    private var ovBroken = false
    private val ovBuf: FloatBuffer = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private var webTex = 0
    private var webSeen = -1
    private var webBmpSeen: Bitmap? = null
    private var webBroken = false
    /** The Groove Bible page, drawn over the whole frame (it is transparent where nothing is shown). */
    private fun drawWeb(sw: Int, sh: Int) {
        val bmp = Overlays.webBmp
        if (bmp == null || webBroken) {
            if (webTex != 0) { try { GLES20.glDeleteTextures(1, intArrayOf(webTex), 0) } catch (_: Throwable) {}; webTex = 0; webSeen = -1; webBmpSeen = null }
            return
        }
        try {
            if (ovProgram == 0) {
                ovProgram = buildProgram(OV_VERTEX, OV_FRAGMENT)
                ovAPos = GLES20.glGetAttribLocation(ovProgram, "aP"); ovATex = GLES20.glGetAttribLocation(ovProgram, "aT")
                ovSampler = GLES20.glGetUniformLocation(ovProgram, "sT"); ovAlpha = GLES20.glGetUniformLocation(ovProgram, "uA")
            }
            if (webTex == 0) {
                val t = IntArray(1); GLES20.glGenTextures(1, t, 0); webTex = t[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, webTex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                webSeen = -1
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, webTex)
            val ver = Overlays.webVer
            if (ver != webSeen || bmp !== webBmpSeen) { GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0); webSeen = ver; webBmpSeen = bmp }
            GLES20.glUseProgram(ovProgram)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glUniform1i(ovSampler, 0)
            GLES20.glUniform1f(ovAlpha, 1f)
            drawOv(0f, 0f, sw.toFloat(), sh.toFloat(), sw, sh)
            GLES20.glDisable(GLES20.GL_BLEND)
        } catch (e: Throwable) {
            webBroken = true
            try { GLES20.glDisable(GLES20.GL_BLEND) } catch (_: Throwable) {}
            Diag.log("Groove Bible layer disabled: ${e.message}")
        }
    }

    private val motion = MotionFlyer()
    private fun drawOverlays(sw: Int, sh: Int) {
        motion.draw(sw, sh, Overlays.bannerStyle, Overlays.tickerOn)
        drawListOverlays(sw, sh)
        drawWeb(sw, sh)
    }

    private fun drawListOverlays(sw: Int, sh: Int) {
        val list = Overlays.list
        if (list.isEmpty() && ovTex.isEmpty()) return        // nothing switched on: the video path is untouched
        if (ovBroken) return
        try {
            if (list !== ovLast) {                           // graphics changed: free old textures
                for ((k, t) in ovTex.entries.toList()) if (list.none { it === k }) { GLES20.glDeleteTextures(1, intArrayOf(t), 0); ovTex.remove(k) }
                ovLast = list
            }
            if (list.isEmpty()) return
            if (ovProgram == 0) {
                ovProgram = buildProgram(OV_VERTEX, OV_FRAGMENT)
                ovAPos = GLES20.glGetAttribLocation(ovProgram, "aP"); ovATex = GLES20.glGetAttribLocation(ovProgram, "aT")
                ovSampler = GLES20.glGetUniformLocation(ovProgram, "sT"); ovAlpha = GLES20.glGetUniformLocation(ovProgram, "uA")
            }
            GLES20.glUseProgram(ovProgram)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            val land = sw >= sh
            val now = System.currentTimeMillis()
            for (ov in list) {
                var tex = ovTex[ov]
                if (tex == null) {
                    val t = IntArray(1); GLES20.glGenTextures(1, t, 0); tex = t[0]
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, ov.bmp, 0)
                    ovTex[ov] = tex
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
                val hPx = (if (land) ov.hLand else ov.hPort) * sh
                var wPx = if (ov.stretchW > 0f) ov.stretchW * sw else hPx * ov.bmp.width / ov.bmp.height
                var h = hPx
                if (!ov.scroll && ov.stretchW <= 0f && wPx > sw * 0.94f) { val f = sw * 0.94f / wPx; wPx *= f; h *= f }
                val y0 = if (ov.middle) (sh - h) / 2f else if (ov.top) ov.my * sh else sh - ov.my * sh - h
                val alpha = if (ov.fade) minOf(1f, (now - ov.born) / 350f) else 1f
                GLES20.glUniform1i(ovSampler, 0)
                GLES20.glUniform1f(ovAlpha, alpha)
                if (ov.scroll) {
                    GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
                    GLES20.glScissor(0, (sh - y0 - h).toInt(), sw, h.toInt() + 1)
                    val period = wPx + 0.15f * sw
                    val offset = (((now - ov.born).toDouble() * Math.abs(ov.speed) * sw / 1000.0) % period).toFloat()   // relative time: epoch-ms in a Float loses precision (that froze the ticker)
                    val rtl = ov.speed >= 0f
                    var i = 0
                    while (i > -4) {
                        val x = if (rtl) sw - offset + i * period else -wPx + offset - i * period
                        if (rtl && x + wPx < 0) break
                        if (!rtl && x > sw) break
                        if (x < sw && x + wPx > 0) drawOv(x, y0, wPx, h, sw, sh)
                        i--
                    }
                    GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
                } else {
                    val x0 = if (ov.center || ov.middle) (sw - wPx) / 2f else if (ov.right) sw - ov.mx * sw - wPx else ov.mx * sw
                    drawOv(x0, y0, wPx, h, sw, sh)
                }
            }
            GLES20.glDisable(GLES20.GL_BLEND)
        } catch (e: Throwable) {
            ovBroken = true                                  // never let a graphics problem break the live video
            try { GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_SCISSOR_TEST) } catch (_: Throwable) {}
            Log.w("CamLink", "overlays disabled: ${e.message}")
            Diag.log("graphics disabled: ${e.message}")
        }
    }

    private fun drawOv(x: Float, y: Float, w: Float, h: Float, sw: Int, sh: Int) {
        val x0 = x / sw * 2f - 1f; val x1 = (x + w) / sw * 2f - 1f
        val yt = 1f - y / sh * 2f; val yb = 1f - (y + h) / sh * 2f
        val v = floatArrayOf(x0, yb, 0f, 1f, x1, yb, 1f, 1f, x0, yt, 0f, 0f, x1, yt, 1f, 0f)
        val buf = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }
        GLES20.glEnableVertexAttribArray(ovAPos); GLES20.glEnableVertexAttribArray(ovATex)
        buf.position(0); GLES20.glVertexAttribPointer(ovAPos, 2, GLES20.GL_FLOAT, false, 16, buf)
        buf.position(2); GLES20.glVertexAttribPointer(ovATex, 2, GLES20.GL_FLOAT, false, 16, buf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(ovAPos); GLES20.glDisableVertexAttribArray(ovATex)
    }

    /** Clockwise rotation (0/90/180/270) that the texture transform matrix applies to the camera picture. */
    private fun textureRotation(): Int = textureRotation(texMat)
    private fun textureRotation(m: FloatArray): Int {
        val m0 = m[0]; val m1 = m[1]
        if (Math.hypot(m0.toDouble(), m1.toDouble()) < 0.5) return 0
        val deg = Math.toDegrees(Math.atan2(m1.toDouble(), m0.toDouble()))
        val q = Math.round(deg / 90.0).toInt() * 90
        return ((-q) % 360 + 360) % 360
    }

    fun release() {
        released = true
        handler.post {
            try { chroma.release() } catch (_: Exception) {}
            try { motion.release() } catch (_: Exception) {}
            try { aiMask.release() } catch (_: Exception) {}
            try { disableNow() } catch (_: Exception) {}
            try { cameraSurface?.release() } catch (_: Exception) {}
            try { texture?.release() } catch (_: Exception) {}
            if (display != EGL14.EGL_NO_DISPLAY) {
                try { EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) } catch (_: Exception) {}
                for (o in outputs) try { EGL14.eglDestroySurface(display, o.egl) } catch (_: Exception) {}
                outputs.clear()
                try { EGL14.eglDestroySurface(display, idleSurface) } catch (_: Exception) {}
                try { EGL14.eglDestroyContext(display, context) } catch (_: Exception) {}
                try { EGL14.eglTerminate(display) } catch (_: Exception) {}
            }
            display = EGL14.EGL_NO_DISPLAY
            thread.quitSafely()
        }
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val sh = GLES20.glCreateShader(type)
            GLES20.glShaderSource(sh, src)
            GLES20.glCompileShader(sh)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(sh) }
            return sh
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private companion object {
        const val OV_VERTEX = """
            attribute vec2 aP;
            attribute vec2 aT;
            varying vec2 vT;
            void main() { gl_Position = vec4(aP, 0.0, 1.0); vT = aT; }
        """
        const val OV_FRAGMENT = """
            precision mediump float;
            varying vec2 vT;
            uniform sampler2D sT;
            uniform float uA;
            void main() { gl_FragColor = texture2D(sT, vT) * uA; }
        """
        const val VERTEX = """
            uniform mat4 uMvp;
            uniform mat4 uTexMat;
            attribute vec4 aPos;
            attribute vec4 aTex;
            varying vec2 vTex;
            void main() {
                gl_Position = uMvp * aPos;
                vTex = (uTexMat * aTex).xy;
            }
        """
        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() {
                gl_FragColor = texture2D(sTex, vTex);
            }
        """
    }
}
