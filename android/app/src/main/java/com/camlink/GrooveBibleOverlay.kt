package com.camlink

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

/**
 * Shows the Groove Bible output page (lower thirds, verses, songs, ticker, timers) on top of the stream.
 * A hidden browser opens the output link; a second phone controls Groove Bible through its relay; this app copies
 * what the page draws onto the picture, so no computer, OBS or vMix is needed. Where nothing is shown the page is transparent.
 * Every step is guarded: a problem here switches the layer off and never touches the live video.
 */
object GrooveBibleOverlay {
    private val ui = Handler(Looper.getMainLooper())
    private var view: WebView? = null
    private var host: ViewGroup? = null
    private var bufA: Bitmap? = null
    private var bufB: Bitmap? = null
    private var front = true
    private var hasContent = false
    private var shown = false
    private var nextProbe = 0L
    private var running = false
    private var frames = 0
    private var w = 1280
    private var h = 720
    @Volatile var status = "Off"
        private set
    @Volatile var onStatus: ((String) -> Unit)? = null

    val isOn: Boolean get() = running

    private fun setStatus(s: String) { if (s != status) { status = s; try { onStatus?.invoke(s) } catch (_: Throwable) {} } }

    /** Turns a pasted link into the one used here: transparent background, and a check that it carries a room and a relay. */
    fun cleanLink(raw: String): Pair<String?, String> {
        val t = raw.trim()
        if (!t.startsWith("http")) return null to "That is not a link. In Groove Bible open Present, then tap Copy output link."
        if (!t.contains("live.html")) return null to "This is not the output link (it should contain live.html). Use Copy output link, not the projector link."
        if (!Regex("[?&]room=[A-Za-z0-9_-]{6,}").containsMatchIn(t)) return null to "The link has no room code. Copy it again from Groove Bible."
        if (!Regex("[?&]r=").containsMatchIn(t)) return null to "The link has no helper address (r=). Copy it again from Groove Bible."
        var u = t.replace(Regex("([?&])proj=1&?"), "$1").trimEnd('&', '?')
        u = if (Regex("([?&])bg=[^&]*").containsMatchIn(u)) u.replace(Regex("([?&])bg=[^&]*"), "$1bg=transparent") else u + (if (u.contains("?")) "&" else "?") + "bg=transparent"
        return u to ""
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun start(activity: Activity, url: String, frameW: Int, frameH: Int) {
        ui.post {
            try {
                stopNow()
                // Render at a moderate size (the page is sized in % of the window, so it looks the same at any size).
                val land = frameW >= frameH
                w = if (land) 1280 else 720; h = if (land) 720 else 1280
                bufA = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bufB = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val wv = WebView(activity.applicationContext)
                wv.setBackgroundColor(Color.TRANSPARENT)
                wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.mediaPlaybackRequiresUserGesture = false
                wv.isVerticalScrollBarEnabled = false; wv.isHorizontalScrollBarEnabled = false
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(v: WebView, u: String?) {
                        // hide the page's own small status label: we show the status in the app instead
                        try { v.evaluateJavascript("(function(){var s=document.createElement('style');s.textContent='#st{display:none!important}';document.head.appendChild(s)})()", null) } catch (_: Throwable) {}
                        setStatus("Page loaded - waiting for Groove Bible")
                    }
                    override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                        if (r.isForMainFrame) { setStatus("Could not open the link (${e.description}). Check the internet."); Diag.log("Groove Bible page error: ${e.description}") }
                    }
                }
                val host = activity.window.decorView as ViewGroup
                host.addView(wv, FrameLayout.LayoutParams(w, h))
                wv.translationY = -(h + 200).toFloat()                // parked above the screen: it is only ever drawn into a picture
                this.host = host; view = wv
                running = true; hasContent = false; shown = false; frames = 0
                setStatus("Opening Groove Bible...")
                wv.loadUrl(url)
                Diag.log("Groove Bible layer: started ${w}x$h")
                ui.post(loop)
            } catch (e: Throwable) {
                Diag.log("Groove Bible layer failed: $e")
                setStatus("Could not start: ${e.message}")
                stopNow()
            }
        }
    }

    fun stop() { ui.post { stopNow() } }

    private fun stopNow() {
        running = false
        ui.removeCallbacks(loop)
        Overlays.webBmp = null; Overlays.webVer++
        try { view?.let { v -> host?.removeView(v); v.stopLoading(); v.destroy() } } catch (_: Throwable) {}
        view = null; host = null; bufA = null; bufB = null
        setStatus("Off")
    }

    private val loop = object : Runnable {
        override fun run() {
            val wv = view ?: return
            if (!running) return
            try {
                val now = SystemClock.uptimeMillis()
                if (now >= nextProbe) {
                    nextProbe = now + 400
                    wv.evaluateJavascript(PROBE) { r ->
                        val t = (r ?: "").trim('"')
                        hasContent = t.startsWith("1")
                        val st = t.substringAfter('|', "")
                        if (st.contains("connected") && !st.contains("connecting")) setStatus("Connected - ready for your remote")
                        else if (st.contains("connecting")) setStatus("Connecting to the Groove Bible relay...")
                        else if (st.contains("no helper")) setStatus("The link has no helper address. Copy it again.")
                    }
                }
                if (hasContent) {
                    val b = if (front) bufA else bufB
                    if (b != null) {
                        b.eraseColor(Color.TRANSPARENT)
                        val c = Canvas(b)
                        wv.draw(c)
                        front = !front
                        Overlays.webBmp = b; Overlays.webVer++
                        shown = true
                        if (++frames == 1) Diag.log("Groove Bible layer: first picture drawn")
                    }
                    ui.postDelayed(this, 66)
                } else {
                    if (shown) { shown = false; Overlays.webBmp = null; Overlays.webVer++ }     // nothing on screen: the video path is untouched
                    ui.postDelayed(this, 150)
                }
            } catch (e: Throwable) {
                Diag.log("Groove Bible layer stopped: $e")
                setStatus("Stopped: ${e.message}")
                stopNow()
            }
        }
    }

    /** Is anything on screen? Returns "1|status text" or "0|status text". */
    private const val PROBE = "(function(){var ids=['ltl','vsl','tkl','cdl','bugl','tml'],r=0;for(var i=0;i<ids.length;i++){var e=document.getElementById(ids[i]);if(e&&e.innerHTML.length>0)r=1}" +
        "var o=document.getElementById('o');if(o&&o.classList.contains('on'))r=1;var c=document.getElementById('capl');if(c&&c.classList.contains('on'))r=1;" +
        "var s=document.getElementById('st');return r+'|'+(s?s.textContent:'')})()"
}
