package com.camlink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.io.File

/** One picture drawn on top of the video (logo, lower third, ticker). Positions are fractions of the frame. */
class Overlay(
    val id: String,
    val bmp: Bitmap,
    val right: Boolean, val top: Boolean,          // which corner it is attached to
    val mx: Float, val my: Float,                  // distance from that corner (fraction of width / height)
    val hLand: Float, val hPort: Float,            // height as a fraction of the frame height (landscape / vertical frame)
    val stretchW: Float = 0f,                      // >0: fixed width fraction (bars); else width follows the picture's shape
    val scroll: Boolean = false, val speed: Float = 0.10f,   // ticker: frame widths per second
    val fade: Boolean = true,
) { val born = System.currentTimeMillis() }

/** Builds the on-screen graphics from the saved settings. Nothing is built (and nothing is drawn) until you switch something on. */
object Overlays {
    @Volatile var list: List<Overlay> = emptyList()
        private set

    @Volatile var ltOn = false
    @Volatile var ltName = ""
    @Volatile var ltTitle = ""
    @Volatile var tickerOn = false
    @Volatile var tickerText = ""
    @Volatile var logoCorner = 1                   // 0 top-left, 1 top-right, 2 bottom-left, 3 bottom-right
    @Volatile var logoOn = true

    fun logoFile(ctx: Context) = File(ctx.filesDir, "logo.png")

    private val cache = HashMap<String, Overlay>()
    private fun cached(key: String, make: () -> Overlay): Overlay = cache.getOrPut(key, make)

    @Synchronized
    fun rebuild(ctx: Context) {
        val out = ArrayList<Overlay>()
        if (!ltOn) cache.keys.removeAll { it.startsWith("lt|") }
        try {
            val lf = logoFile(ctx)
            if (logoOn && lf.exists()) {
                out += cached("logo|$logoCorner|${lf.lastModified()}") {
                    val b = BitmapFactory.decodeFile(lf.path) ?: throw IllegalStateException("logo unreadable")
                    Overlay("logo", b, logoCorner == 1 || logoCorner == 3, logoCorner <= 1, 0.025f, 0.035f, 0.13f, 0.08f)
                }
            }
            if (ltOn && (ltName.isNotBlank() || ltTitle.isNotBlank())) out += cached("lt|$ltName|$ltTitle|$tickerOn") { lowerThird(ltName.trim(), ltTitle.trim()) }
            if (tickerOn && tickerText.isNotBlank()) {
                out += cached("tbar") { tickerBar() }
                out += cached("ttxt|$tickerText") { tickerStrip(tickerText.trim().take(110)) }
                if (cache.size > 12) cache.keys.filter { it.startsWith("ttxt|") && it != "ttxt|$tickerText" }.forEach { cache.remove(it) }
            }
        } catch (e: Throwable) { Diag.log("overlays: ${e.message}") }
        list = out
    }

    private fun lowerThird(name: String, title: String): Overlay {
        val w = 900; val h = 170
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.parseColor("#E6101828"); c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 18f, 18f, p)
        p.color = Color.parseColor("#2F80ED"); c.drawRoundRect(RectF(0f, 0f, 14f, h.toFloat()), 7f, 7f, p)
        p.color = Color.WHITE; p.typeface = Typeface.DEFAULT_BOLD; p.textSize = 60f
        c.drawText(ellipsize(name, p, w - 70f), 40f, if (title.isBlank()) 108f else 84f, p)
        if (title.isNotBlank()) {
            p.color = Color.parseColor("#C9D3E6"); p.typeface = Typeface.DEFAULT; p.textSize = 38f
            c.drawText(ellipsize(title, p, w - 70f), 40f, 140f, p)
        }
        return Overlay("lt", b, false, false, 0.03f, if (tickerOn) 0.10f else 0.07f, 0.17f, 0.085f)
    }

    private fun tickerBar(): Overlay {
        val b = Bitmap.createBitmap(16, 64, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.parseColor("#F2101828"))
        val p = Paint(); p.color = Color.parseColor("#2F80ED"); c.drawRect(0f, 0f, 16f, 5f, p)
        return Overlay("tbar", b, false, false, 0f, 0f, 0.06f, 0.04f, stretchW = 1f, fade = false)
    }

    private fun tickerStrip(text: String): Overlay {
        val p = Paint(Paint.ANTI_ALIAS_FLAG); p.color = Color.WHITE; p.typeface = Typeface.DEFAULT_BOLD; p.textSize = 38f
        val tw = p.measureText(text).toInt() + 30
        val w = tw.coerceIn(200, 4000)
        val b = Bitmap.createBitmap(w, 64, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawText(text, 15f, 44f, p)
        return Overlay("ttxt", b, false, false, 0f, 0f, 0.06f, 0.04f, scroll = true, speed = 0.09f, fade = false)
    }

    private fun ellipsize(s: String, p: Paint, max: Float): String {
        if (p.measureText(s) <= max) return s
        var t = s
        while (t.length > 1 && p.measureText("$t…") > max) t = t.dropLast(1)
        return "$t…"
    }

    /** Save a picked logo (scaled down, with transparency kept) so it survives restarts. */
    fun saveLogo(ctx: Context, src: Bitmap) {
        val m = 600
        val s = minOf(1f, m.toFloat() / maxOf(src.width, src.height))
        val b = if (s < 1f) Bitmap.createScaledBitmap(src, (src.width * s).toInt().coerceAtLeast(1), (src.height * s).toInt().coerceAtLeast(1), true) else src
        logoFile(ctx).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    fun clearLogo(ctx: Context) { logoFile(ctx).delete() }
}
