package com.camlink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Green-screen settings (shared by the screen and the GL thread). */
object Chroma {
    @Volatile var enabled = false
    @Volatile var ai = false                 // false = green/blue cloth, true = AI person cut-out (no cloth)
    @Volatile var keyBlue = false            // false = green screen, true = blue screen
    @Volatile var sim = 0.25f                // how much of the colour is removed
    @Volatile var smooth = 0.10f             // soft edge
    @Volatile var spill = 0.5f               // removes the green/blue glow on hair and edges
    @Volatile var bgMode = 0                 // 0 colour, 1 picture, 2 looping video, 3 blurred real background
    @Volatile var bgColor = 0xFF0D1B3E.toInt()
    @Volatile var imagePath: String? = null
    @Volatile var videoPath: String? = null

    fun imageFile(c: Context) = File(c.filesDir, "bg_image.png")
    fun videoFile(c: Context) = File(c.filesDir, "bg_video.mp4")

    fun load(c: Context, p: android.content.SharedPreferences) {
        keyBlue = p.getBoolean("ckBlue", false); ai = p.getBoolean("ckAi", false); sim = p.getFloat("ckSim", 0.25f); smooth = p.getFloat("ckSmooth", 0.10f)
        spill = p.getFloat("ckSpill", 0.5f); bgMode = p.getInt("ckBg", 0).coerceIn(0, 3); bgColor = p.getInt("ckColor", 0xFF0D1B3E.toInt())
        imagePath = imageFile(c).takeIf { it.exists() }?.path
        videoPath = videoFile(c).takeIf { it.exists() }?.path
    }

    fun saveImage(c: Context, open: () -> java.io.InputStream?): Boolean {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) return false
        var ss = 1
        while (maxOf(o.outWidth, o.outHeight) / ss > 2400) ss *= 2
        val src = open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = ss }) } ?: return false
        val s = minOf(1f, 1920f / maxOf(src.width, src.height))
        val b = if (s < 1f) Bitmap.createScaledBitmap(src, (src.width * s).toInt().coerceAtLeast(1), (src.height * s).toInt().coerceAtLeast(1), true) else src
        imageFile(c).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        imagePath = imageFile(c).path
        return true
    }

    fun saveVideo(c: Context, open: () -> java.io.InputStream?): Boolean {
        val tmp = File(c.filesDir, "bg_video.tmp")
        open()?.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } } ?: return false
        val f = videoFile(c)
        f.delete()
        if (!tmp.renameTo(f)) return false
        videoPath = f.path
        return true
    }
}

/** Runs on the GL thread: draws the new background and owns the key shader. */
class ChromaPipeline {
    private var built = false
    private var failed = false
    private var progImg = 0
    private var progVid = 0
    var keyProg = 0; private set
    // key program locations
    var kPos = 0; var kTex = 0; var kMvp = 0; var kTexMat = 0
    private var kKey = 0; private var kSim = 0; private var kSmooth = 0; private var kSpill = 0; private var kType = 0
    private var kMode = 0; private var kEdge = 0; private var kRot = 0; private var kMask = 0
    var blurProg = 0; private set
    var bPos = 0; var bTex = 0; var bMvp = 0; var bTexMat = 0; private var bRad = 0

    private var imgTex = 0
    private var imgPath: String? = null
    private var imgStamp = 0L
    private var imgW = 1; private var imgH = 1

    private var vidTex = 0
    private var vidST: SurfaceTexture? = null
    private var player: MediaPlayer? = null
    private var vidPath: String? = null
    private var vidReady = false
    private var vidW = 1; private var vidH = 1
    private val vidNew = AtomicBoolean(false)
    private val vidMat = FloatArray(16)
    private val ident = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    // picture textures have row 0 at the top; video textures are read through the surface matrix (bottom-left origin)
    private val texImg: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)); position(0) }
    private val texVid: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0) }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
        val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
        return s
    }
    private fun program(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private fun build() {
        if (built) return
        progImg = program(BG_VERT, BG_FRAG_2D)
        progVid = program(BG_VERT, BG_FRAG_OES)
        keyProg = program(KEY_VERT, KEY_FRAG)
        kPos = GLES20.glGetAttribLocation(keyProg, "aPos"); kTex = GLES20.glGetAttribLocation(keyProg, "aTex")
        kMvp = GLES20.glGetUniformLocation(keyProg, "uMvp"); kTexMat = GLES20.glGetUniformLocation(keyProg, "uTexMat")
        kKey = GLES20.glGetUniformLocation(keyProg, "uKey"); kSim = GLES20.glGetUniformLocation(keyProg, "uSim")
        kSmooth = GLES20.glGetUniformLocation(keyProg, "uSmooth"); kSpill = GLES20.glGetUniformLocation(keyProg, "uSpill"); kType = GLES20.glGetUniformLocation(keyProg, "uType")
        kMode = GLES20.glGetUniformLocation(keyProg, "uMode"); kEdge = GLES20.glGetUniformLocation(keyProg, "uEdge")
        kRot = GLES20.glGetUniformLocation(keyProg, "uRot"); kMask = GLES20.glGetUniformLocation(keyProg, "sMask")
        blurProg = program(KEY_VERT, BLUR_FRAG)
        bPos = GLES20.glGetAttribLocation(blurProg, "aPos"); bTex = GLES20.glGetAttribLocation(blurProg, "aTex")
        bMvp = GLES20.glGetUniformLocation(blurProg, "uMvp"); bTexMat = GLES20.glGetUniformLocation(blurProg, "uTexMat"); bRad = GLES20.glGetUniformLocation(blurProg, "uRad")
        built = true
    }

    fun setBlurUniforms() { GLES20.glUniform1f(bRad, 0.018f) }

    /** Make everything ready. Returns false if the GPU refused (then the normal picture is used). */
    fun ready(): Boolean {
        if (failed) return false
        return try { build(); true } catch (e: Throwable) { failed = true; android.util.Log.w("CamLink", "chroma: ${e.message}"); false }
    }

    /** extraDeg = how far this output turns the picture (clockwise); the AI mask is stored upright and is turned the same way. */
    fun setKeyUniforms(extraDeg: Int, ai: Boolean) {
        val r = Math.toRadians(-extraDeg.toDouble()); val cs = Math.cos(r).toFloat(); val sn = Math.sin(r).toFloat()
        GLES20.glUniformMatrix2fv(kRot, 1, false, floatArrayOf(cs, sn, -sn, cs), 0)
        GLES20.glUniform1i(kMode, if (ai) 1 else 0); GLES20.glUniform1i(kMask, 1)
        GLES20.glUniform1f(kEdge, maxOf(Chroma.smooth, 0.04f))
        if (Chroma.keyBlue) GLES20.glUniform3f(kKey, 0.10f, 0.20f, 0.90f) else GLES20.glUniform3f(kKey, 0.10f, 0.80f, 0.20f)
        GLES20.glUniform1f(kSim, Chroma.sim); GLES20.glUniform1f(kSmooth, Chroma.smooth.coerceAtLeast(0.005f)); GLES20.glUniform1f(kSpill, Chroma.spill)
        GLES20.glUniform1i(kType, if (Chroma.keyBlue) 1 else 0)
    }

    /** Fills the output with the chosen background (colour, picture or looping video). */
    fun drawBackground(sw: Int, sh: Int) {
        val c = Chroma.bgColor
        GLES20.glClearColor(((c shr 16) and 0xFF) / 255f, ((c shr 8) and 0xFF) / 255f, (c and 0xFF) / 255f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        try {
            if (Chroma.bgMode == 1) drawPicture(sw, sh) else if (Chroma.bgMode == 2) drawVideo(sw, sh) else idleVideo()
        } catch (e: Throwable) { android.util.Log.w("CamLink", "chroma bg: ${e.message}") }
        if (Chroma.bgMode != 2) idleVideo()
    }

    private fun crop(iw: Int, ih: Int, sw: Int, sh: Int): FloatArray {
        val ao = sw.toFloat() / sh; val ai = iw.toFloat() / ih
        return if (ai > ao) { val sx = ao / ai; floatArrayOf(sx, 1f, (1f - sx) / 2f, 0f) } else { val sy = ai / ao; floatArrayOf(1f, sy, 0f, (1f - sy) / 2f) }
    }

    private fun drawPicture(sw: Int, sh: Int) {
        val path = Chroma.imagePath ?: return
        val f = File(path); if (!f.exists()) return
        if (path != imgPath || f.lastModified() != imgStamp || imgTex == 0) {
            val bmp = BitmapFactory.decodeFile(path) ?: return
            if (imgTex == 0) { val t = IntArray(1); GLES20.glGenTextures(1, t, 0); imgTex = t[0] }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, imgTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            imgW = bmp.width; imgH = bmp.height; bmp.recycle(); imgPath = path; imgStamp = f.lastModified()
        }
        GLES20.glUseProgram(progImg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, imgTex)
        drawQuad(progImg, crop(imgW, imgH, sw, sh), ident, texImg)
    }

    private fun drawVideo(sw: Int, sh: Int) {
        val path = Chroma.videoPath ?: return
        if (!File(path).exists()) return
        if (player == null || vidPath != path) startVideo(path)
        if (!vidReady) return
        if (vidNew.getAndSet(false)) try { vidST?.updateTexImage(); vidST?.getTransformMatrix(vidMat) } catch (_: Exception) {}
        GLES20.glUseProgram(progVid)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, vidTex)
        drawQuad(progVid, crop(vidW, vidH, sw, sh), vidMat, texVid)
    }

    private fun drawQuad(p: Int, cr: FloatArray, m: FloatArray, tex: FloatBuffer) {
        val aP = GLES20.glGetAttribLocation(p, "aP"); val aT = GLES20.glGetAttribLocation(p, "aT")
        GLES20.glUniform4f(GLES20.glGetUniformLocation(p, "uC"), cr[0], cr[1], cr[2], cr[3])
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uM"), 1, false, m, 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "sT"), 0)
        quad.position(0); tex.position(0)
        GLES20.glEnableVertexAttribArray(aP); GLES20.glVertexAttribPointer(aP, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glEnableVertexAttribArray(aT); GLES20.glVertexAttribPointer(aT, 2, GLES20.GL_FLOAT, false, 8, tex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aP); GLES20.glDisableVertexAttribArray(aT)
    }

    private fun startVideo(path: String) {
        idleVideo()
        vidPath = path; vidReady = false
        var rot = 0; var w = 0; var h = 0
        try {
            val r = MediaMetadataRetriever(); r.setDataSource(path)
            rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            r.release()
        } catch (_: Exception) {}
        if (rot % 180 != 0) { val t = w; w = h; h = t }
        vidW = if (w > 0) w else 1920; vidH = if (h > 0) h else 1080
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); vidTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, vidTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR); GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE); GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val st = SurfaceTexture(vidTex); vidST = st
        st.setOnFrameAvailableListener { vidNew.set(true) }
        android.opengl.Matrix.setIdentityM(vidMat, 0)
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setDataSource(path); mp.setSurface(Surface(st)); mp.isLooping = true; mp.setVolume(0f, 0f)
            mp.setOnPreparedListener { p -> try { p.start(); vidReady = true } catch (_: Exception) {} }
            mp.setOnErrorListener { _, _, _ -> vidReady = false; true }
            mp.prepareAsync()
        } catch (e: Exception) { android.util.Log.w("CamLink", "bg video: ${e.message}") }
    }

    /** Stop the background video (saves battery when it is not shown). */
    fun idleVideo() {
        if (player == null && vidST == null) return
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        try { vidST?.release() } catch (_: Exception) {}
        if (vidTex != 0) { GLES20.glDeleteTextures(1, intArrayOf(vidTex), 0); vidTex = 0 }
        player = null; vidST = null; vidReady = false; vidPath = null
    }

    fun release() { idleVideo() }

    private companion object {
        const val BG_VERT = """
            attribute vec2 aP;
            attribute vec2 aT;
            uniform vec4 uC;
            uniform mat4 uM;
            varying vec2 vT;
            void main() { gl_Position = vec4(aP, 0.0, 1.0); vT = (uM * vec4(aT * uC.xy + uC.zw, 0.0, 1.0)).xy; }
        """
        const val BG_FRAG_2D = """
            precision mediump float;
            varying vec2 vT;
            uniform sampler2D sT;
            void main() { gl_FragColor = vec4(texture2D(sT, vT).rgb, 1.0); }
        """
        const val BG_FRAG_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vT;
            uniform samplerExternalOES sT;
            void main() { gl_FragColor = vec4(texture2D(sT, vT).rgb, 1.0); }
        """
        const val KEY_VERT = """
            uniform mat4 uMvp;
            uniform mat4 uTexMat;
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat2 uRot;
            varying vec2 vTex;
            varying vec2 vMask;
            void main() { gl_Position = uMvp * aPos; vTex = (uTexMat * aTex).xy; vMask = uRot * aPos.xy + 0.5; }
        """
        // Blurred copy of the real background (13 taps in a ring around each point)
        const val BLUR_FRAG = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            uniform float uRad;
            void main() {
                vec3 s = texture2D(sTex, vTex).rgb;
                for (int i = 0; i < 12; i++) {
                    float a = float(i) * 0.5236;
                    float r = (mod(float(i), 2.0) < 1.0) ? uRad : uRad * 0.5;
                    s += texture2D(sTex, vTex + vec2(cos(a), sin(a)) * r).rgb;
                }
                gl_FragColor = vec4(s / 13.0, 1.0);
            }
        """
        // Distance in the colour plane (not brightness) from the screen colour: dark and bright parts of the screen both go.
        const val KEY_FRAG = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            uniform vec3 uKey;
            uniform float uSim;
            uniform float uSmooth;
            uniform float uSpill;
            uniform int uType;
            uniform int uMode;
            uniform float uEdge;
            uniform sampler2D sMask;
            varying vec2 vMask;
            vec2 cbcr(vec3 c) { return vec2(-0.169 * c.r - 0.331 * c.g + 0.5 * c.b, 0.5 * c.r - 0.419 * c.g - 0.081 * c.b); }
            void main() {
                vec3 c = texture2D(sTex, vTex).rgb;
                if (uMode == 1) {
                    float m = texture2D(sMask, vMask).r;
                    float am = smoothstep(0.5 - uEdge, 0.5 + uEdge, m);
                    gl_FragColor = vec4(c * am, am);
                    return;
                }
                float d = distance(cbcr(c), cbcr(uKey));
                float a = smoothstep(uSim, uSim + uSmooth, d);
                if (uType == 0) { float lim = (c.r + c.b) * 0.5; c.g = min(c.g, mix(c.g, lim, uSpill)); }
                else { float lim = (c.r + c.g) * 0.5; c.b = min(c.b, mix(c.b, lim, uSpill)); }
                gl_FragColor = vec4(c * a, a);
            }
        """
    }
}
