package com.camlink

import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.GLES20
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "AI background" without a green cloth. A small copy of the picture (upright) is read back from the GPU about 15-20 times a second,
 * Google's on-phone person-segmentation model marks where the person is, and that mask goes back to the GPU as a texture.
 * Nothing leaves the phone. Runs on the GL thread (capture / bind); the model's answer arrives on the main thread.
 */
class AiMask {
    private var seg: Segmenter? = null
    private var broken = false
    private var fbo = 0
    private var fboTex = 0
    private var fw = 0
    private var fh = 0
    private val busy = AtomicBoolean(false)
    private var last = 0L
    private var buf: ByteBuffer? = null
    @Volatile private var pending: ByteArray? = null
    @Volatile private var pw = 0
    @Volatile private var ph = 0
    private var maskTex = 0
    @Volatile var working = false; private set       // true once the model has answered at least once

    fun wantFrame(): Boolean = !broken && !busy.get() && SystemClock.elapsedRealtime() - last >= 45

    fun begin(w: Int, h: Int) {
        if (fbo == 0 || w != fw || h != fh) {
            if (fbo != 0) { GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0); GLES20.glDeleteTextures(1, intArrayOf(fboTex), 0) }
            val t = IntArray(1); GLES20.glGenTextures(1, t, 0); fboTex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            val f = IntArray(1); GLES20.glGenFramebuffers(1, f, 0); fbo = f[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0)
            fw = w; fh = h
            buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
    }

    /** The upright small picture has just been drawn: read it back and hand it to the model. */
    fun finish() {
        val b = buf ?: return
        b.clear()
        GLES20.glReadPixels(0, 0, fw, fh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val raw = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        b.rewind(); raw.copyPixelsFromBuffer(b)
        val flipped = Bitmap.createBitmap(raw, 0, 0, fw, fh, Matrix().apply { preScale(1f, -1f) }, false)   // GPU rows start at the bottom
        raw.recycle()
        val s = seg ?: try {
            Segmentation.getClient(SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build()).also { seg = it }
        } catch (e: Throwable) { broken = true; android.util.Log.w("CamLink", "AI mask: ${e.message}"); flipped.recycle(); return }
        busy.set(true); last = SystemClock.elapsedRealtime()
        s.process(InputImage.fromBitmap(flipped, 0))
            .addOnSuccessListener { m ->
                try {
                    val w = m.width; val h = m.height
                    val fb = m.buffer; fb.rewind()
                    val out = ByteArray(w * h)
                    for (y in 0 until h) for (x in 0 until w) out[(h - 1 - y) * w + x] = (fb.getFloat().coerceIn(0f, 1f) * 255f).toInt().toByte()   // rows bottom-first, like the GPU
                    pw = w; ph = h; pending = out; working = true
                } catch (e: Throwable) { android.util.Log.w("CamLink", "AI mask read: ${e.message}") }
                flipped.recycle(); busy.set(false)
            }
            .addOnFailureListener { e -> android.util.Log.w("CamLink", "AI mask: ${e.message}"); flipped.recycle(); busy.set(false) }
    }

    /** Bind the latest mask to the currently active texture unit (uploads it if a new one arrived). */
    fun bind() {
        if (maskTex == 0) {
            val t = IntArray(1); GLES20.glGenTextures(1, t, 0); maskTex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            // until the model answers, show the whole picture
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, 1, 1, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(byteArrayOf(-1)))
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        val p = pending
        if (p != null) {
            pending = null
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, pw, ph, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(p))
        }
    }

    /** AI switched off: free the model. */
    fun idle() { if (seg != null && !busy.get()) { try { seg?.close() } catch (_: Exception) {}; seg = null; working = false } }
    fun release() { try { seg?.close() } catch (_: Exception) {}; seg = null }
}
