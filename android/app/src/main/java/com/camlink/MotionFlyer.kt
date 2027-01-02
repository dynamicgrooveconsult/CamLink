package com.camlink

import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Runs on the GL thread. Plays a looping motion background / video flyer and draws it over the camera (full frame, bottom band or corner). */
class MotionFlyer {
    private var prog = 0
    private var tex = 0
    private var st: SurfaceTexture? = null
    private var player: MediaPlayer? = null
    private var path: String? = null
    private var ready = false
    private var vw = 1920; private var vh = 1080
    private val fresh = AtomicBoolean(false)
    private val mat = FloatArray(16)
    private var broken = false
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private val tc: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0) }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
        val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
        return s
    }

    fun draw(sw: Int, sh: Int, style: Int, tickerOn: Boolean) {
        val p = Overlays.motionPath
        if (p == null || broken) { idle(); return }
        try {
            if (player == null || path != p) start(p)
            if (!ready) return
            if (prog == 0) {
                prog = GLES20.glCreateProgram()
                GLES20.glAttachShader(prog, compile(GLES20.GL_VERTEX_SHADER, VERT)); GLES20.glAttachShader(prog, compile(GLES20.GL_FRAGMENT_SHADER, FRAG))
                GLES20.glLinkProgram(prog)
                val ok = IntArray(1); GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, ok, 0); check(ok[0] != 0) { "link" }
            }
            if (fresh.getAndSet(false)) try { st?.updateTexImage(); st?.getTransformMatrix(mat) } catch (_: Exception) {}
            // where on the frame: full / bottom band / corner
            val rx: Int; val ry: Int; val rw: Int; val rh: Int
            when (style) {
                1 -> { rw = sw; rh = (sh * 0.22f).toInt().coerceAtLeast(2); rx = 0; ry = if (tickerOn) (sh * 0.10f).toInt() else (sh * 0.02f).toInt() }
                2 -> { rw = (sw * 0.34f).toInt().coerceAtLeast(2); rh = (rw * 9 / 16).coerceAtLeast(2); rx = (sw * 0.02f).toInt(); ry = if (tickerOn) (sh * 0.10f).toInt() else (sh * 0.04f).toInt() }
                else -> { rx = 0; ry = 0; rw = sw; rh = sh }
            }
            GLES20.glViewport(rx, ry, rw, rh)
            GLES20.glUseProgram(prog)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
            val ao = rw.toFloat() / rh; val ai = vw.toFloat() / vh      // fill the area, cropping the overflow
            val c = if (ai > ao) { val sx = ao / ai; floatArrayOf(sx, 1f, (1f - sx) / 2f, 0f) } else { val sy = ai / ao; floatArrayOf(1f, sy, 0f, (1f - sy) / 2f) }
            val aP = GLES20.glGetAttribLocation(prog, "aP"); val aT = GLES20.glGetAttribLocation(prog, "aT")
            GLES20.glUniform4f(GLES20.glGetUniformLocation(prog, "uC"), c[0], c[1], c[2], c[3])
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uM"), 1, false, mat, 0)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "sT"), 0)
            quad.position(0); tc.position(0)
            GLES20.glEnableVertexAttribArray(aP); GLES20.glVertexAttribPointer(aP, 2, GLES20.GL_FLOAT, false, 8, quad)
            GLES20.glEnableVertexAttribArray(aT); GLES20.glVertexAttribPointer(aT, 2, GLES20.GL_FLOAT, false, 8, tc)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aP); GLES20.glDisableVertexAttribArray(aT)
            GLES20.glViewport(0, 0, sw, sh)
        } catch (e: Throwable) {
            broken = true
            try { GLES20.glViewport(0, 0, sw, sh) } catch (_: Throwable) {}
            Diag.log("Motion flyer disabled: ${e.message}")
            idle()
        }
    }

    private fun start(p: String) {
        idle()
        path = p; ready = false
        var rot = 0; var w = 0; var h = 0
        try {
            val r = MediaMetadataRetriever(); r.setDataSource(p)
            rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            r.release()
        } catch (_: Exception) {}
        if (rot % 180 != 0) { val t = w; w = h; h = t }
        vw = if (w > 0) w else 1920; vh = if (h > 0) h else 1080
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); tex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val s = SurfaceTexture(tex); st = s
        s.setOnFrameAvailableListener { fresh.set(true) }
        android.opengl.Matrix.setIdentityM(mat, 0)
        val mp = MediaPlayer(); player = mp
        try {
            mp.setDataSource(p); mp.setSurface(Surface(s)); mp.isLooping = true; mp.setVolume(0f, 0f)     // the music is separate; the motion picture is silent
            mp.setOnPreparedListener { pl -> try { pl.start(); ready = true } catch (_: Exception) {} }
            mp.setOnErrorListener { _, _, _ -> ready = false; true }
            mp.prepareAsync()
        } catch (e: Exception) { Diag.log("Motion flyer: ${e.message}") }
    }

    /** Stop playing (saves battery when the flyer is hidden). */
    fun idle() {
        if (player == null && st == null) return
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        try { st?.release() } catch (_: Exception) {}
        if (tex != 0) { try { GLES20.glDeleteTextures(1, intArrayOf(tex), 0) } catch (_: Throwable) {}; tex = 0 }
        player = null; st = null; ready = false; path = null
    }

    fun release() { idle() }

    private companion object {
        const val VERT = """
            attribute vec2 aP;
            attribute vec2 aT;
            uniform vec4 uC;
            uniform mat4 uM;
            varying vec2 vT;
            void main() { gl_Position = vec4(aP, 0.0, 1.0); vT = (uM * vec4(aT * uC.xy + uC.zw, 0.0, 1.0)).xy; }
        """
        const val FRAG = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vT;
            uniform samplerExternalOES sT;
            void main() { gl_FragColor = vec4(texture2D(sT, vT).rgb, 1.0); }
        """
    }
}
