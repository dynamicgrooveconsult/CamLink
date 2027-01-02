package com.camlink

import android.Manifest
import android.animation.ObjectAnimator
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.text.DateFormat
import java.util.Date

/** How the phone reaches the PC. Wi-Fi and USB both use the phone-is-the-server TCP mode. */
private enum class Conn(val mode: Mode, val tile: String) {
    WIFI(Mode.TCP_SERVER, "Wi-Fi"),
    USB(Mode.TCP_SERVER, "USB Cable"),
    SRT_LISTEN(Mode.SRT_LISTENER, "SRT Listen"),
    SRT_CALL(Mode.SRT_CALLER, "SRT Caller"),
    BONDED(Mode.SRT_BONDED, "Bonded"),
    LIVE(Mode.RTMP, "Broadcast"),
}

typealias Destinations0 = Dest

private enum class Page { HOME, RECS, AUDIO, ABOUT, SETTINGS }

class MainActivity : AppCompatActivity() {
    private val ui = Handler(Looper.getMainLooper())
    private var cams: List<CamInfo> = emptyList()
    private val fpsOptions = listOf(24, 25, 30, 50, 60)
    private val audioRates = listOf(96, 128, 192, 256)
    private var conn = Conn.WIFI
    private var vertical = false
    private var hubWasConnected = false
    private var pairingPending = false
    private var page = Page.HOME
    private var fullscreen = false
    private var ctlPort = Control.DEFAULT_HUB_PORT
    private var lastErrorShown: String? = null
    private var lastSavedShown: String? = null
    private var levelSmooth = 0f

    private val prefs by lazy { getSharedPreferences("camlink", Context.MODE_PRIVATE) }
    private val pickBgImage = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) Thread {
            val ok = try { Chroma.saveImage(applicationContext) { contentResolver.openInputStream(uri) } } catch (_: Throwable) { false }
            ui.post { if (ok) { Chroma.bgMode = 1; prefs.edit().putInt("ckBg", 1).apply(); toast("Background picture set") } else toast("Could not read that picture"); chromaRefresh() }
        }.start()
    }
    private val pickBgVideo = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) { toast("Loading background video…"); Thread {
            val ok = try { Chroma.saveVideo(applicationContext) { contentResolver.openInputStream(uri) } } catch (_: Throwable) { false }
            ui.post { if (ok) { Chroma.bgMode = 2; prefs.edit().putInt("ckBg", 2).apply(); toast("Background video set (plays in a loop, no sound)") } else toast("Could not read that video"); chromaRefresh() }
        }.start() }
    }
    private var chromaRefresh: () -> Unit = {}

    /** Green screen card: on/off, key colour, three sliders, and the background (colour / picture / looping video). */
    private fun setupChromaUi() {
        val row = v<View>(R.id.bannerPick).parent as? LinearLayout ?: return
        val col = row.parent as? LinearLayout ?: return
        var at = col.indexOfChild(row) + 1
        fun add(vw: View) { col.addView(vw, at++) }
        fun chip(t: String) = TextView(this).apply {
            text = t; gravity = android.view.Gravity.CENTER; setTextColor(0xFFFFFFFF.toInt()); textSize = 13f; setTypeface(typeface, android.graphics.Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_tile); isClickable = true; isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(3); marginEnd = dp(3) }
        }
        fun rowOf(vararg c: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
            c.forEach { addView(it) }
        }
        val title = TextView(this).apply {
            text = "REMOVE BACKGROUND - green cloth or AI"; setTextColor(0xFFFFFFFF.toInt()); textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) }
        }
        val note = TextView(this).apply { text = "GREEN CLOTH: best edges - hang a green or blue cloth behind you and light it evenly.\nAI: no cloth needed, one person in frame, uses more battery. Works on the screen, in the stream and in recordings."; setTextColor(0xFF9AA4B2.toInt()); textSize = 12f }
        val onB = chip("REMOVAL: OFF"); val keyB = chip("KEY: GREEN"); val methodB = chip("METHOD: GREEN CLOTH")
        fun slider(label: String, init: Float, max: Float, set: (Float) -> Unit): View {
            val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, 0) }
            val t = TextView(this).apply { text = label; setTextColor(0xFFCBD5E1.toInt()); textSize = 12f }
            val sb = SeekBar(this).apply {
                this.max = 100; progress = (init / max * 100).toInt().coerceIn(0, 100)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { if (u) set(p / 100f * max) }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) { prefs.edit().putFloat("ckSim", Chroma.sim).putFloat("ckSmooth", Chroma.smooth).putFloat("ckSpill", Chroma.spill).apply() }
                })
            }
            l.addView(t); l.addView(sb); return l
        }
        val bgCol = chip("COLOUR"); val bgImg = chip("PICTURE"); val bgVid = chip("VIDEO"); val bgBlur = chip("BLUR")
        val chCol = chip("CHANGE COLOUR"); val chImg = chip("CHOOSE PICTURE"); val chVid = chip("CHOOSE VIDEO")
        chromaRefresh = {
            onB.text = if (Chroma.enabled) "REMOVAL: ON" else "REMOVAL: OFF"
            methodB.text = if (Chroma.ai) "METHOD: AI (no cloth)" else "METHOD: GREEN CLOTH"
            keyB.visibility = if (Chroma.ai) View.GONE else View.VISIBLE
            onB.setBackgroundResource(if (Chroma.enabled) R.drawable.bg_btn_green else R.drawable.bg_tile)
            keyB.text = if (Chroma.keyBlue) "KEY: BLUE" else "KEY: GREEN"
            listOf(bgCol, bgImg, bgVid, bgBlur).forEachIndexed { i, b -> b.setBackgroundResource(if (Chroma.bgMode == i) R.drawable.bg_btn_green else R.drawable.bg_tile) }
        }
        onB.setOnClickListener { Chroma.enabled = !Chroma.enabled; if (Chroma.enabled && Chroma.bgMode == 1 && Chroma.imagePath == null) Chroma.bgMode = 0; chromaRefresh() }
        keyB.setOnClickListener { Chroma.keyBlue = !Chroma.keyBlue; prefs.edit().putBoolean("ckBlue", Chroma.keyBlue).apply(); chromaRefresh() }
        methodB.setOnClickListener {
            Chroma.ai = !Chroma.ai; prefs.edit().putBoolean("ckAi", Chroma.ai).apply(); chromaRefresh()
            if (Chroma.ai) toast("AI background: keep one person in the picture. If the phone gets warm or the video stutters, switch back to the green cloth.")
        }
        fun mode(i: Int) { Chroma.bgMode = i; prefs.edit().putInt("ckBg", i).apply(); chromaRefresh() }
        bgBlur.setOnClickListener { mode(3) }
        bgCol.setOnClickListener { mode(0) }
        bgImg.setOnClickListener { if (Chroma.imagePath == null) pickBgImage.launch("image/*") else mode(1) }
        bgVid.setOnClickListener { if (Chroma.videoPath == null) pickBgVideo.launch("video/*") else mode(2) }
        chImg.setOnClickListener { pickBgImage.launch("image/*") }
        chVid.setOnClickListener { pickBgVideo.launch("video/*") }
        chCol.setOnClickListener {
            val names = arrayOf("Dark blue", "Black", "White", "Grey", "Red", "Green", "Purple", "Orange", "Gold", "Type a colour code…")
            val vals = intArrayOf(0xFF0D1B3E.toInt(), 0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF808080.toInt(), 0xFFB91C1C.toInt(), 0xFF15803D.toInt(), 0xFF6D28D9.toInt(), 0xFFEA580C.toInt(), 0xFFCA8A04.toInt())
            AlertDialog.Builder(this).setTitle("Background colour").setItems(names) { _, i ->
                if (i < vals.size) { Chroma.bgColor = vals[i]; Chroma.bgMode = 0; prefs.edit().putInt("ckColor", vals[i]).putInt("ckBg", 0).apply(); chromaRefresh() }
                else {
                    val e = EditText(this).apply { hint = "for example 1E90FF"; setSingleLine() }
                    AlertDialog.Builder(this).setTitle("Colour code (6 letters/numbers)").setView(e).setPositiveButton("OK") { _, _ ->
                        try { val c = (0xFF000000L or e.text.toString().trim().trimStart('#').toLong(16)).toInt(); Chroma.bgColor = c; Chroma.bgMode = 0; prefs.edit().putInt("ckColor", c).putInt("ckBg", 0).apply(); chromaRefresh() } catch (_: Exception) { toast("Not a valid colour code") }
                    }.setNegativeButton("Cancel", null).show()
                }
            }.setNegativeButton("Cancel", null).show()
        }
        add(title); add(note); add(rowOf(onB, methodB)); add(rowOf(keyB))
        add(slider("How much green to remove (raise until the cloth disappears)", Chroma.sim, 0.45f) { Chroma.sim = it.coerceAtLeast(0.02f) })
        add(slider("Soft edge (hair and outline)", Chroma.smooth, 0.30f) { Chroma.smooth = it })
        add(slider("Remove green glow on skin and hair", Chroma.spill, 1f) { Chroma.spill = it })
        add(TextView(this).apply { text = "New background:"; setTextColor(0xFFCBD5E1.toInt()); textSize = 12f; setPadding(0, dp(10), 0, 0) })
        add(rowOf(bgCol, bgImg, bgVid, bgBlur)); add(rowOf(chCol, chImg, chVid))
        chromaRefresh()
    }

    private val pickFileVideo = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            var name = "video"
            try { contentResolver.query(uri, null, null, null, null)?.use { c -> if (c.moveToFirst()) { val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME); if (i >= 0) name = c.getString(i) } } } catch (_: Throwable) {}
            prefs.edit().putString("fileVideoUri", uri.toString()).putString("fileVideoName", name).apply()
            showFileRow()
            if (!StreamEngine.streaming) refreshPreviewConfig()
        }
    }
    // ---- Groove Bible lower thirds / verses / songs on the stream
    private fun setupGrooveBible() {
        val et = v<EditText>(R.id.gbLink)
        et.setText(prefs.getString("gbLink", "") ?: "")
        et.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) { prefs.edit().putString("gbLink", e?.toString().orEmpty()).apply() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        GrooveBibleOverlay.onStatus = { st -> ui.post { try { v<TextView>(R.id.gbInfo).text = st; refreshGb() } catch (_: Throwable) {} } }
        v<View>(R.id.gbToggle).setOnClickListener {
            if (GrooveBibleOverlay.isOn) { GrooveBibleOverlay.stop(); prefs.edit().putBoolean("gbOn", false).apply() }
            else startGrooveBible(true)
            refreshGb()
        }
        refreshGb()
    }
    private fun startGrooveBible(userTap: Boolean) {
        val (url, err) = GrooveBibleOverlay.cleanLink(v<EditText>(R.id.gbLink).text.toString())
        if (url == null) { if (userTap) { toast(err); v<TextView>(R.id.gbInfo).text = err }; return }
        val c = StreamEngine.pipeCfg
        GrooveBibleOverlay.start(this, url, if (c.width > 0) c.width else 1920, if (c.height > 0) c.height else 1080)
        prefs.edit().putBoolean("gbOn", true).apply()
    }
    private fun refreshGb() {
        val on = GrooveBibleOverlay.isOn
        v<TextView>(R.id.gbToggle).text = if (on) "HIDE GROOVE BIBLE" else "SHOW GROOVE BIBLE"
        v<View>(R.id.gbToggle).setBackgroundResource(if (on) R.drawable.bg_btn_stop else R.drawable.bg_tile)
    }

    private fun refreshPlayBtn() {
        try { v<View>(R.id.btnPlayFile).visibility = if (StreamEngine.fileWaiting()) View.VISIBLE else View.GONE } catch (_: Throwable) {}
    }
    private fun showFileRow() {
        val sel = cams.getOrNull(v<Spinner>(R.id.camera).selectedItemPosition)?.id == FileMedia.ID
        v<View>(R.id.fileRow).visibility = if (sel) View.VISIBLE else View.GONE
        v<TextView>(R.id.fileName).text = prefs.getString("fileVideoName", null) ?: "No video chosen yet"
    }
    private fun setupFileRow() {
        v<View>(R.id.btnPickVideo).setOnClickListener {
            if (StreamEngine.streaming) { toast("Stop streaming first to change the video"); return@setOnClickListener }
            try { pickFileVideo.launch(arrayOf("video/*")) } catch (_: Exception) { toast("No file picker found on this phone") }
        }
        val sw = v<android.widget.Switch>(R.id.fileLoop)
        sw.isChecked = prefs.getBoolean("fileLoop", false)
        sw.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("fileLoop", on).apply() }
        val au = v<android.widget.Switch>(R.id.fileAuto)
        au.isChecked = prefs.getBoolean("fileAutoPlay", false)
        au.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("fileAutoPlay", on).apply() }
        v<View>(R.id.btnPlayFile).setOnClickListener { StreamEngine.playFile(); toast("Video playing from the beginning"); refreshPlayBtn() }
        showFileRow()
    }

    private val pickRecFolder = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                prefs.edit().putString("recStore", "external").putString("recTree", uri.toString()).apply()
                toast("Recordings will be saved to the chosen folder")
            } catch (_: Exception) { toast("Could not use that folder, pick another") }
            showRecStore()
        }
    }
    private val pickBanner = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            val isVideo = (contentResolver.getType(uri) ?: "").startsWith("video/")
            if (isVideo) toast("Loading the motion background...")
            Thread {
                try {
                    val ok = if (isVideo) Overlays.saveFlyerVideo(applicationContext) { contentResolver.openInputStream(uri) }
                             else Overlays.saveBanner(applicationContext) { contentResolver.openInputStream(uri) }
                    if (ok) { Overlays.bannerOn = true; Overlays.rebuild(applicationContext); applyFlyerMusic(); ui.post { toast(if (isVideo) "Motion background is now showing" else "Flyer is now showing on the stream"); refreshProd() } }
                    else ui.post { toast("Could not read that file") }
                } catch (e: Throwable) { ui.post { toast("Could not read that file") } }
            }.start()
        }
    }
    private val pickMusic = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            toast("Loading the music...")
            Thread {
                val ok = try { MusicBed.save(applicationContext) { contentResolver.openInputStream(uri) } } catch (_: Throwable) { false }
                ui.post { if (ok) { toast("Music saved. It plays while the flyer shows."); applyFlyerMusic() } else toast("Could not read that music file"); refreshProd() }
            }.start()
        }
    }
    /** Music follows the flyer: on while it shows, off the moment it is hidden. */
    private fun applyFlyerMusic() { try { MusicBed.init(applicationContext); MusicBed.setWanted(Overlays.bannerOn && MusicBed.has(applicationContext)) } catch (_: Throwable) {} }
    private val pickLogo = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) Thread {
            try {
                val bmp = contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it) }
                if (bmp != null) { Overlays.saveLogo(applicationContext, bmp); Overlays.logoOn = true; Overlays.rebuild(applicationContext); ui.post { toast("Logo added") } }
                else ui.post { toast("Could not read that picture") }
            } catch (e: Exception) { ui.post { toast("Could not read that picture") } }
        }.start()
    }
    private val scan = registerForActivityResult(ScanContract()) { r -> r.contents?.let { applyPairing(it) } }
    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (fullscreen) setFullscreen(false) else if (page != Page.HOME) showPage(Page.HOME)
        }
    }

    private val previewSurfaces = HashMap<String, Surface>()

    // ------------------------------------------------------------------ views
    private fun <T : View> v(id: Int): T = findViewById(id)
    private fun text(id: Int) = v<EditText>(id).text.toString().trim()
    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private var cardShape = -1
    /** The Home picture is exactly what is sent: 16:9 wide for landscape, a tall 9:16 card for vertical. */
    private fun adaptPreviewShape() {
        val want = if (vertical) 1 else 0
        if (cardShape == want) return
        cardShape = want
        val card = v<View>(R.id.previewCard)
        val lp = card.layoutParams as android.widget.LinearLayout.LayoutParams
        if (want == 0) {
            lp.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ((resources.displayMetrics.widthPixels - dp(20)) * 9) / 16
            lp.gravity = android.view.Gravity.NO_GRAVITY
        } else {
            lp.height = dp(400); lp.width = dp(400) * 9 / 16
            lp.gravity = android.view.Gravity.CENTER_HORIZONTAL
        }
        card.layoutParams = lp
    }

    private val ticker = object : Runnable {
        override fun run() {
            try { refreshLive() } catch (_: Exception) { }
            try { scanUsbCameras() } catch (_: Exception) { }
            try { showBattery() } catch (_: Exception) { }
            try { adaptPreviewShape() } catch (_: Exception) { }
            try { refreshObsCard() } catch (_: Exception) { }
            try { tickLive() } catch (_: Exception) { }
            try { refreshHealth() } catch (_: Exception) { }
            try {
                @Suppress("DEPRECATION")
                StreamEngine.displayDeg = when (windowManager.defaultDisplay.rotation) {
                    android.view.Surface.ROTATION_90 -> 90; android.view.Surface.ROTATION_180 -> 180
                    android.view.Surface.ROTATION_270 -> 270; else -> 0 }
            } catch (_: Exception) { }
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.activity_main)
        if (applicationInfo.targetSdkVersion >= 35) {          // Play Store build (Android 15+ draws edge to edge): keep content clear of the status / navigation bars
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(android.R.id.content)) { view, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)

        setupAdapters()
        if (!hasPerms()) requestPerms()
        loadCameras()
        restorePrefs()
        setupPreviews()
        setupHome()
        setupSettings()
        setupAudio()
        setupNav()
        refreshConn()
        refreshRecordingsCount()
        showPage(Page.HOME)
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onStart() {
        super.onStart()
        StreamEngine.activityVisible = true
        try { StreamEngine.clearError() } catch (e: Throwable) { Diag.log("onStart: $e") }
        try { startControl() } catch (e: Throwable) { Diag.log("onStart control: $e") }
        try { startPreviewIfPossible() } catch (e: Throwable) { Diag.log("onStart preview: $e") }
        showLastCrash()
        if (prefs.getBoolean("gbOn", false) && !GrooveBibleOverlay.isOn) startGrooveBible(false)
    }

    /** If the app crashed last time, show what happened (with a COPY button) so it can be sent for fixing. */
    private fun showLastCrash() {
        try {
            val f = java.io.File(filesDir, "crash.txt")
            if (!f.exists()) return
            val t = f.readText(); f.delete()
            AlertDialog.Builder(this).setTitle("The app closed unexpectedly last time")
                .setMessage("Sorry about that. Please tap COPY and send it so it can be fixed.\n\n" + t.take(1500))
                .setPositiveButton("COPY") { _, _ -> copyLink(t) }.setNegativeButton("Close", null).show()
        } catch (_: Throwable) { }
    }

    // ---- picture in picture: keep the picture on screen (and the live going) while you use another app
    private var inPip = false
    private fun pipParams(): android.app.PictureInPictureParams.Builder {
        val b = android.app.PictureInPictureParams.Builder().setAspectRatio(if (vertical) android.util.Rational(9, 16) else android.util.Rational(16, 9))
        if (android.os.Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(StreamEngine.streaming).setSeamlessResizeEnabled(true)
        return b
    }
    private fun tryEnterPip() {
        if (android.os.Build.VERSION.SDK_INT < 26 || inPip) return
        if (!StreamEngine.streaming && !StreamEngine.recording) return
        try { enterPictureInPictureMode(pipParams().build()) } catch (e: Throwable) { Diag.log("PiP: $e") }
    }
    override fun onDestroy() { try { GrooveBibleOverlay.onStatus = null; GrooveBibleOverlay.stop() } catch (_: Throwable) {}; super.onDestroy() }
    override fun onUserLeaveHint() { super.onUserLeaveHint(); tryEnterPip() }
    override fun onPictureInPictureModeChanged(on: Boolean, c: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(on, c)
        inPip = on
        try {
            val fs = v<View>(R.id.fsOverlay)
            if (on) {
                fs.visibility = View.VISIBLE
                for (id in intArrayOf(R.id.btnFsClose, R.id.btnFsRotate, R.id.fsBattery, R.id.btnFsPhoto, R.id.fsZoom, R.id.fsInfo)) v<View>(id).visibility = View.GONE
            } else {
                for (id in intArrayOf(R.id.btnFsClose, R.id.btnFsRotate, R.id.fsBattery, R.id.btnFsPhoto, R.id.fsZoom)) v<View>(id).visibility = View.VISIBLE
                if (!fullscreen) fs.visibility = View.GONE
            }
        } catch (e: Throwable) { Diag.log("PiP ui: $e") }
    }

    private val zoomTick = object : Runnable {
        override fun run() {
            try {
                val z = StreamEngine.zoomNow()
                val s = "%.1f×".format(z)
                v<TextView>(R.id.zoomRead).text = s
                v<TextView>(R.id.fsZoom).text = s
                v<TextView>(R.id.zoomLabel).text = "Zoom ${"%.1f".format(z)}x"
                val hi = StreamEngine.zoomRange().second
                v<View>(R.id.zoom2).visibility = if (hi >= 2f) View.VISIBLE else View.GONE
                v<View>(R.id.zoom3).visibility = if (hi >= 5f) View.VISIBLE else View.GONE
            } catch (_: Exception) { }
            ui.postDelayed(this, 80)
        }
    }

    @Suppress("ClickableViewAccessibility")
    private fun attachPinch(view: View) {
        val sd = android.view.ScaleGestureDetector(this, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                StreamEngine.zoomBy(Math.pow(d.scaleFactor.toDouble(), 1.8).toFloat()); return true
            }
        })
        view.setOnTouchListener { _, e ->
            sd.onTouchEvent(e)
            if (e.pointerCount > 1 || sd.isInProgress) { view.parent?.requestDisallowInterceptTouchEvent(true); true } else false
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if ((page == Page.HOME || fullscreen) && StreamEngine.controller() != null) {
            if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP) { StreamEngine.zoomBy(1.25f); return true }
            if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) { StreamEngine.zoomBy(0.8f); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onResume() { super.onResume(); ui.post(ticker); ui.post(zoomTick) }

    override fun onPause() { super.onPause(); meter.stop(); ui.removeCallbacks(ticker); ui.removeCallbacks(zoomTick); if (!StreamEngine.streaming) Nets.stop(); savePrefs() }

    override fun onStop() {
        super.onStop()
        if (inPip && (StreamEngine.streaming || StreamEngine.recording)) return       // small window still showing the picture
        StreamEngine.activityVisible = false
        if (fullscreen) setFullscreen(false)
        Thread { try { StreamEngine.releasePreviewIfIdle(); StreamEngine.releaseControlIfIdle() } catch (e: Throwable) { Diag.log("onStop release: $e") } }.start()
    }

    // ------------------------------------------------------------------ setup

    private fun spinnerAdapter(items: List<String>) =
        ArrayAdapter(this, R.layout.item_spinner, items).also { it.setDropDownViewResource(R.layout.item_spinner_dropdown) }

    private fun setupAdapters() {
        v<Spinner>(R.id.fps).adapter = spinnerAdapter(fpsOptions.map { "$it fps" })
        v<Spinner>(R.id.codec).adapter = spinnerAdapter(listOf("HEVC / H.265 (best quality per Mbps)", "H.264 (most compatible)"))
        v<Spinner>(R.id.orient).adapter = spinnerAdapter(listOf(
            "AUTO (upright however you hold the phone)", "Fixed: no rotation", "Fixed: rotate 90°",
            "Fixed: rotate 180°", "Fixed: rotate 270°"))
        v<Spinner>(R.id.audioBitrate).adapter = spinnerAdapter(audioRates.map { "$it kbps" + if (it == 128) "  (default)" else "" })
    }

    private var camCb: android.hardware.camera2.CameraManager.AvailabilityCallback? = null
    /** Plugging in / removing a USB or HDMI camera refreshes the camera list by itself (not while streaming). */
    private fun watchCameras() {
        if (camCb != null) return
        val mgr = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val cb = object : android.hardware.camera2.CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(id: String) { if (!StreamEngine.streaming && hasPerms() && CameraCatalog.list(this@MainActivity).size != cams.size) runOnUiThread { val keep = cams.getOrNull(v<Spinner>(R.id.camera).selectedItemPosition)?.id; loadCameras(); keep?.let { k -> cams.indexOfFirst { it.id == k }.takeIf { it >= 0 }?.let { v<Spinner>(R.id.camera).setSelection(it) } } } }
            override fun onCameraUnavailable(id: String) {}
        }
        camCb = cb
        // USB cameras (UVC driver) announce themselves through USB, not Camera2.
        val usbRx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) { ui.postDelayed({ reloadCamerasKeep() }, 600) }
        }
        val f = android.content.IntentFilter().apply { addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED) }
        try { if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbRx, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(usbRx, f) } catch (_: Exception) {}
        try { mgr.registerAvailabilityCallback(cb, android.os.Handler(android.os.Looper.getMainLooper())) } catch (_: Exception) {}
    }

    private fun reloadCamerasKeep() {
        if (StreamEngine.streaming || !hasPerms()) return
        val keep = cams.getOrNull(v<Spinner>(R.id.camera).selectedItemPosition)?.id
        loadCameras()
        keep?.let { k -> cams.indexOfFirst { it.id == k }.takeIf { it >= 0 }?.let { v<Spinner>(R.id.camera).setSelection(it) } }
    }

    /** Phone battery % (with a bolt while charging) in the Home header and in full screen; turns amber/red when low. */
    private fun showBattery() {
        val i = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val lvl = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1); val sc = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
        if (lvl < 0 || sc <= 0) return
        val pct = lvl * 100 / sc
        val st = i.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        val chg = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL
        val txt = (if (chg) "⚡ " else "\uD83D\uDD0B ") + "$pct%"
        val col = if (!chg && pct <= 15) 0xFFFF5252.toInt() else if (!chg && pct <= 30) 0xFFFFB300.toInt() else 0xFFFFFFFF.toInt()
        for (id in intArrayOf(R.id.batteryBadge, R.id.fsBattery)) v<TextView>(id).apply { text = txt; setTextColor(col) }
    }

    private var usbScanTick = 0
    /** Every 2 seconds: if a USB camera appeared or went away and the list does not show it yet, refresh the list. */
    private var usbSig = "-"
    private fun scanUsbCameras() {
        if (++usbScanTick % 4 != 0 || StreamEngine.streaming || !hasPerms()) return
        val now = UvcCatalog.list(this).map { it.id }.sorted()
        try {
            val um = getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
            val sig = um.deviceList.values.joinToString("; ") { d -> "${d.productName ?: d.deviceName} class=${d.deviceClass} video=${UvcCatalog.isUvc(d)} perm=${um.hasPermission(d)}" }
            if (sig != usbSig) { usbSig = sig; Diag.log("USB devices: " + sig.ifEmpty { "none" }) }
        } catch (_: Throwable) {}
        val shown = cams.filter { it.id.startsWith(UvcCatalog.PREFIX) }.map { it.id }.sorted()
        if (now != shown) reloadCamerasKeep()
    }

    private fun loadCameras() {
        watchCameras()
        cams = if (hasPerms()) CameraCatalog.list(this) else emptyList()
        v<Spinner>(R.id.camera).adapter = spinnerAdapter(cams.map { it.label })
        filledCam = -1
        fillResolutions()
    }

    private fun phoneIp(): String? {
        val l = StreamEngine.localAddresses().map { it.substringBefore(' ') to it.substringAfter('(').substringBefore(')') }
        return (l.firstOrNull { it.second.startsWith("wlan") || it.second.startsWith("ap") || it.second.startsWith("swlan") }
            ?: l.firstOrNull { it.second.startsWith("eth") || it.second.startsWith("rndis") } ?: l.firstOrNull())?.first
    }

    private var obsUrlShown = ""
    private fun refreshObsCard() {
        val ip = phoneIp()
        val port = text(R.id.port).toIntOrNull() ?: 5000
        val url = when {
            ip == null -> "Connect the phone to Wi-Fi first"
            conn.mode == Mode.TCP_SERVER -> "tcp://$ip:$port"
            conn.mode == Mode.SRT_LISTENER -> "srt://$ip:$port?mode=caller"
            else -> "Pick Wi-Fi (phone is the server) to use OBS directly"
        }
        if (url != obsUrlShown) { obsUrlShown = url; v<TextView>(R.id.obsUrl).text = url }
        val live = conn.mode == Mode.RTMP
        v<View>(R.id.obsUrl).visibility = if (live) View.GONE else View.VISIBLE
        v<View>(R.id.obsHelp).visibility = if (live) View.GONE else View.VISIBLE
        v<View>(R.id.obsCopy).visibility = if (live) View.GONE else View.VISIBLE
        v<View>(R.id.liveCard).visibility = if (live) View.VISIBLE else View.GONE
        v<TextView>(R.id.obsTitle).text = if (live) "Go live on social platforms" else "Connect OBS directly (no PC app needed)"
        v<View>(R.id.obsLive).setBackgroundResource(if (live) R.drawable.bg_btn_start else R.drawable.bg_tile)
        val srt = conn.mode == Mode.SRT_LISTENER
        val tcp = conn.mode == Mode.TCP_SERVER
        v<View>(R.id.obsTcp).setBackgroundResource(if (tcp) R.drawable.bg_btn_start else R.drawable.bg_tile)
        v<View>(R.id.obsSrt).setBackgroundResource(if (srt) R.drawable.bg_btn_start else R.drawable.bg_tile)
        v<TextView>(R.id.obsHelp).text = if (srt)
            "SRT survives Wi-Fi drops without freezing. In OBS: Sources → + → Media Source → untick Local File → paste this address → Input Format: mpegts → Network Buffering 0 MB → OK. Start streaming on the phone first, then add/refresh the source. Right-click the source → Transform → Fit to screen."
        else
            "Phone and PC on the same Wi-Fi. In OBS: Sources → + → Media Source → untick Local File → paste this address → Input Format: mpegts → Network Buffering 0 MB → OK. Then right-click the source → Transform → Fit to screen."
    }

    // ------------------------------------------------------------------ production tools: shape, backup, graphics

    private fun setupProd() {
        vertical = prefs.getBoolean("vertical", false)
        v<Switch>(R.id.backupRec).isChecked = prefs.getBoolean("backup", false)
        v<Switch>(R.id.backupRec).setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("backup", on).apply() }
        Overlays.logoCorner = prefs.getInt("logoCorner", 1)
        Overlays.bannerStyle = prefs.getInt("bannerStyle", 0).coerceIn(0, 2)
        Chroma.load(applicationContext, prefs)
        v<EditText>(R.id.ltName).setText(prefs.getString("ltName", "")); v<EditText>(R.id.ltTitle).setText(prefs.getString("ltTitle", ""))
        v<EditText>(R.id.tickerText).setText(prefs.getString("tickerText", ""))
        Overlays.ltName = text(R.id.ltName); Overlays.ltTitle = text(R.id.ltTitle); Overlays.tickerText = text(R.id.tickerText)
        fun shape(vert: Boolean) {
            if (StreamEngine.running) { toast("Stop streaming first, then change the shape"); return }
            vertical = vert; prefs.edit().putBoolean("vertical", vert).apply(); adaptPreviewShape(); refreshProd()
        }
        v<View>(R.id.shapeLand).setOnClickListener { shape(false) }
        v<View>(R.id.shapeVert).setOnClickListener { shape(true) }
        val watch = { id: Int, apply: (String) -> Unit ->
            v<EditText>(id).addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    apply(s?.toString().orEmpty())
                    prefs.edit().putString("ltName", text(R.id.ltName)).putString("ltTitle", text(R.id.ltTitle)).putString("tickerText", text(R.id.tickerText)).apply()
                    if (Overlays.ltOn || Overlays.tickerOn) Overlays.rebuild(applicationContext)
                }
            })
        }
        watch(R.id.ltName) { Overlays.ltName = it }
        watch(R.id.ltTitle) { Overlays.ltTitle = it }
        watch(R.id.tickerText) { Overlays.tickerText = it }
        setupGrooveBible()
        v<View>(R.id.ltToggle).setOnClickListener {
            if (!Overlays.ltOn && Overlays.ltName.isBlank() && Overlays.ltTitle.isBlank()) { toast("Type a name or title first"); return@setOnClickListener }
            Overlays.ltOn = !Overlays.ltOn; Overlays.rebuild(applicationContext); refreshProd()
        }
        v<View>(R.id.tickerToggle).setOnClickListener {
            if (!Overlays.tickerOn && Overlays.tickerText.isBlank()) { toast("Type the ticker text first"); return@setOnClickListener }
            Overlays.tickerOn = !Overlays.tickerOn; Overlays.rebuild(applicationContext); refreshProd()
        }
        Overlays.tickerDir = prefs.getInt("tickerDir", 1); Overlays.tickerSpeedIdx = prefs.getInt("tickerSpeed", 2)
        fun tickerChanged() {
            prefs.edit().putInt("tickerDir", Overlays.tickerDir).putInt("tickerSpeed", Overlays.tickerSpeedIdx).apply()
            Overlays.rebuild(applicationContext)
            v<TextView>(R.id.tickerInfo).text = "Moves " + (if (Overlays.tickerDir > 0) "right to left" else "left to right") + " - speed ${Overlays.tickerSpeedIdx + 1} of 6"
        }
        tickerChanged()
        v<View>(R.id.tickerLeft).setOnClickListener { Overlays.tickerDir = 1; tickerChanged() }
        v<View>(R.id.tickerRight).setOnClickListener { Overlays.tickerDir = -1; tickerChanged() }
        v<View>(R.id.tickerSlow).setOnClickListener { Overlays.tickerSpeedIdx = (Overlays.tickerSpeedIdx - 1).coerceAtLeast(0); tickerChanged() }
        v<View>(R.id.tickerFast).setOnClickListener { Overlays.tickerSpeedIdx = (Overlays.tickerSpeedIdx + 1).coerceAtMost(5); tickerChanged() }
        v<View>(R.id.logoPick).setOnClickListener { pickLogo.launch("image/*") }
        setupChromaUi()
        v<View>(R.id.bannerPick).setOnClickListener { pickBanner.launch(arrayOf("image/*", "video/*")) }
        v<View>(R.id.musicPick).setOnClickListener { pickMusic.launch(arrayOf("audio/*")) }
        v<View>(R.id.musicClear).setOnClickListener { MusicBed.clear(applicationContext); toast("Music removed"); refreshProd() }
        v<View>(R.id.bannerToggle).setOnClickListener {
            if (!Overlays.hasFlyer(applicationContext)) { pickBanner.launch(arrayOf("image/*", "video/*")); return@setOnClickListener }
            Overlays.bannerOn = !Overlays.bannerOn; Overlays.rebuild(applicationContext); applyFlyerMusic(); refreshProd()
        }
        v<View>(R.id.bannerStyle).setOnClickListener {
            Overlays.bannerStyle = (Overlays.bannerStyle + 1) % 3
            prefs.edit().putInt("bannerStyle", Overlays.bannerStyle).apply(); Overlays.rebuild(applicationContext); refreshProd()
        }
        v<View>(R.id.logoClear).setOnClickListener { Overlays.clearLogo(applicationContext); Overlays.rebuild(applicationContext); toast("Logo removed") }
        v<View>(R.id.logoCorner).setOnClickListener {
            Overlays.logoCorner = (Overlays.logoCorner + 1) % 4
            prefs.edit().putInt("logoCorner", Overlays.logoCorner).apply(); Overlays.rebuild(applicationContext); refreshProd()
        }
        Overlays.rebuild(applicationContext)
        refreshProd()
    }

    // ------------------------------------------------------------------ pro camera, profiles, welcome

    private val wbNames = listOf("Auto", "Daylight", "Cloudy", "Indoor bulbs (tungsten)", "Fluorescent")
    private val wbModes = listOf(1, 5, 6, 2, 3)      // CONTROL_AWB_MODE_AUTO, DAYLIGHT, CLOUDY_DAYLIGHT, INCANDESCENT, FLUORESCENT

    private fun setupPro() {
        StreamEngine.proFocusManual = prefs.getBoolean("focusMan", false)
        StreamEngine.proFocus = prefs.getInt("focusVal", 0) / 100f
        StreamEngine.proAwb = wbModes[prefs.getInt("wb", 0).coerceIn(0, wbModes.size - 1)]
        val seek = v<SeekBar>(R.id.focusSeek)
        seek.progress = prefs.getInt("focusVal", 0)
        fun paint() {
            val man = StreamEngine.proFocusManual
            v<View>(R.id.focusAuto).setBackgroundResource(if (!man) R.drawable.bg_btn_start else R.drawable.bg_tile)
            v<View>(R.id.focusMan).setBackgroundResource(if (man) R.drawable.bg_btn_start else R.drawable.bg_tile)
            seek.visibility = if (man) View.VISIBLE else View.GONE
            v<TextView>(R.id.focusLabel).text = if (man) "Focus: manual (slide from far to near)" else "Focus: automatic"
        }
        v<View>(R.id.focusAuto).setOnClickListener {
            StreamEngine.proFocusManual = false; prefs.edit().putBoolean("focusMan", false).apply(); paint(); StreamEngine.applyPro()
        }
        v<View>(R.id.focusMan).setOnClickListener {
            if ((StreamEngine.controller()?.minFocusDistance() ?: 0f) <= 0f) { toast("This camera does not support manual focus"); return@setOnClickListener }
            StreamEngine.proFocusManual = true; prefs.edit().putBoolean("focusMan", true).apply(); paint(); StreamEngine.applyPro()
        }
        seek.setOnSeekBarChangeListener(simpleSeek { p ->
            StreamEngine.proFocus = p / 100f; prefs.edit().putInt("focusVal", p).apply(); StreamEngine.applyPro()
        })
        val wb = v<Spinner>(R.id.wbMode)
        wb.adapter = spinnerAdapter(wbNames)
        wb.setSelection(prefs.getInt("wb", 0).coerceIn(0, wbModes.size - 1))
        wb.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                StreamEngine.proAwb = wbModes[pos]; prefs.edit().putInt("wb", pos).apply(); StreamEngine.applyPro()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        // framing grid (phone screen only - never sent)
        val grid = object : View(this) {
            private val paint = android.graphics.Paint().apply { color = 0x88FFFFFF.toInt(); strokeWidth = dp(1).toFloat() }
            override fun onDraw(c: android.graphics.Canvas) {
                for (i in 1..2) {
                    c.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), paint)
                    c.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, paint)
                }
            }
        }
        grid.isClickable = false; grid.visibility = if (prefs.getBoolean("grid", false)) View.VISIBLE else View.GONE
        (v<View>(R.id.previewCard) as android.widget.FrameLayout).addView(grid, 1, android.widget.FrameLayout.LayoutParams(-1, -1))
        v<Switch>(R.id.gridOn).isChecked = prefs.getBoolean("grid", false)
        v<Switch>(R.id.gridOn).setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("grid", on).apply(); grid.visibility = if (on) View.VISIBLE else View.GONE }
        paint()
    }

    private fun setupProfiles() {
        fun label() {
            val a = prefs.getString("activeProfile", null)
            v<TextView>(R.id.profActive).text = if (a != null) "Loaded profile: $a" else "Save your whole setup once (quality, destinations, mic, graphics) and load it with one tap."
        }
        label()
        v<View>(R.id.profSave).setOnClickListener {
            val box = EditText(this).apply { hint = "Profile name (for example: Church Sunday)"; setSingleLine(); setText(prefs.getString("activeProfile", "") ) }
            val pad = dp(20)
            val wrap = LinearLayout(this).apply { setPadding(pad, dp(8), pad, 0); addView(box, LinearLayout.LayoutParams(-1, -2)) }
            AlertDialog.Builder(this).setTitle("Save this setup").setView(wrap)
                .setPositiveButton("Save") { _, _ ->
                    val n = box.text.toString().trim()
                    if (n.isEmpty()) { toast("Give the profile a name"); return@setPositiveButton }
                    savePrefs()
                    Profiles.save(prefs, n); prefs.edit().putString("activeProfile", n).apply(); label(); toast("Saved: $n")
                }.setNegativeButton("Cancel", null).show()
        }
        v<View>(R.id.profLoad).setOnClickListener {
            if (StreamEngine.running) { toast("Stop streaming first, then load a profile"); return@setOnClickListener }
            val names = Profiles.names(prefs)
            if (names.isEmpty()) { toast("No saved profiles yet - tap SAVE first"); return@setOnClickListener }
            AlertDialog.Builder(this).setTitle("Load which setup?").setItems(names.toTypedArray()) { _, i ->
                if (Profiles.load(prefs, names[i])) { toast("Loaded: ${names[i]}"); skipSave = true; recreate() } else toast("Could not load that profile")
            }.setNegativeButton("Cancel", null).show()
        }
        v<View>(R.id.profDel).setOnClickListener {
            val names = Profiles.names(prefs)
            if (names.isEmpty()) { toast("No saved profiles"); return@setOnClickListener }
            AlertDialog.Builder(this).setTitle("Delete which profile?").setItems(names.toTypedArray()) { _, i ->
                Profiles.delete(prefs, names[i]); toast("Deleted: ${names[i]}")
            }.setNegativeButton("Cancel", null).show()
        }
    }

    private fun maybeWelcome() {
        if (prefs.getBoolean("welcomed", false)) return
        prefs.edit().putBoolean("welcomed", true).apply()
        AlertDialog.Builder(this).setTitle("Welcome to Groove CamLink")
            .setMessage("Turn your phone into a professional camera.\n\nHow do you want to use it first?")
            .setPositiveButton("Go live (Facebook, YouTube…)") { _, _ -> setConn(Conn.LIVE); refreshObsCard(); toast("Tap + ADD DESTINATION, then START STREAMING") }
            .setNegativeButton("Stream to OBS") { _, _ -> setConn(Conn.WIFI); refreshObsCard(); toast("Copy the address into OBS, then START STREAMING") }
            .setNeutralButton("Skip", null).show()
    }

    private fun refreshProd() {
        v<View>(R.id.shapeLand).setBackgroundResource(if (!vertical) R.drawable.bg_btn_start else R.drawable.bg_tile)
        v<View>(R.id.shapeVert).setBackgroundResource(if (vertical) R.drawable.bg_btn_start else R.drawable.bg_tile)
        v<TextView>(R.id.ltToggle).text = if (Overlays.ltOn) "HIDE LOWER THIRD" else "SHOW LOWER THIRD"
        v<View>(R.id.ltToggle).setBackgroundResource(if (Overlays.ltOn) R.drawable.bg_btn_stop else R.drawable.bg_tile)
        v<TextView>(R.id.tickerToggle).text = if (Overlays.tickerOn) "HIDE TICKER" else "SHOW TICKER"
        v<View>(R.id.tickerToggle).setBackgroundResource(if (Overlays.tickerOn) R.drawable.bg_btn_stop else R.drawable.bg_tile)
        v<TextView>(R.id.bannerToggle).text = if (Overlays.bannerOn) "HIDE FLYER" else "SHOW FLYER"
        v<TextView>(R.id.musicInfo).text = (if (Overlays.flyerVideoFile(applicationContext).exists()) "Motion background chosen. " else if (Overlays.bannerFile(applicationContext).exists()) "Picture flyer chosen. " else "No flyer yet. ") + (if (MusicBed.has(applicationContext)) "Music ready: plays while the flyer shows, stops when you hide it." else "Add music if you want sound with the flyer.")
        v<View>(R.id.bannerToggle).setBackgroundResource(if (Overlays.bannerOn) R.drawable.bg_btn_stop else R.drawable.bg_tile)
        v<TextView>(R.id.bannerStyle).text = "STYLE: " + listOf("FULL", "BOTTOM", "CORNER")[Overlays.bannerStyle]
        v<TextView>(R.id.logoCorner).text = "LOGO: " + listOf("TOP LEFT", "TOP RIGHT", "BOTTOM LEFT", "BOTTOM RIGHT")[Overlays.logoCorner]
    }

    // ------------------------------------------------------------------ Studio panel: real health numbers, destinations, shortcuts

    // ------------------------------------------------------------------ camera mixer

    private var mixIds: List<String> = emptyList()
    private var mixBusy = false
    private var mixCam1 = ""
    private var mixSig = ""
    private var mixTick = 0

    private fun fillMixSpinner() {
        val list = StreamEngine.mixCandidates(applicationContext)
        mixIds = list.map { it.id }
        mixSig = mixIds.joinToString(",") + "|" + StreamEngine.camera1Id()
        val sp = v<Spinner>(R.id.mixCam)
        mixBusy = true
        sp.adapter = spinnerAdapter(listOf("Off - one camera only") + list.map { it.label })
        val i = mixIds.indexOf(StreamEngine.mixCamId)
        sp.setSelection(if (i >= 0) i + 1 else 0)
        mixBusy = false
        if (StreamEngine.mixCamId.isNotEmpty() && i < 0) {      // the saved camera 2 is gone (unplugged) or cannot run with camera 1
            prefs.edit().putString("mixCam2", "").apply()
            Thread { try { StreamEngine.setCamera2(applicationContext, "") } catch (_: Throwable) {} }.start()
        }
    }

    private fun setupMixer() {
        StreamEngine.mixCamId = prefs.getString("mixCam2", "") ?: ""
        v<Spinner>(R.id.mixCam).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(pr: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (mixBusy) return
                val cid = if (pos == 0) "" else mixIds.getOrNull(pos - 1) ?: ""
                prefs.edit().putString("mixCam2", cid).apply()
                StreamEngine.mixCamId = cid
                Thread { try { StreamEngine.setCamera2(applicationContext, cid) } catch (_: Throwable) {} }.start()
            }
            override fun onNothingSelected(pr: AdapterView<*>?) {}
        }
        v<View>(R.id.mixBtn1).setOnClickListener { StreamEngine.mixTo(false, v<Switch>(R.id.mixFade).isChecked); refreshMixer() }
        v<View>(R.id.mixBtn2).setOnClickListener { StreamEngine.mixTo(true, v<Switch>(R.id.mixFade).isChecked); refreshMixer() }
        v<SeekBar>(R.id.mixSeek).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) StreamEngine.mixSetLevel(p / 100f) }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        ui.postDelayed({ try { fillMixSpinner() } catch (_: Throwable) {} }, 600)
    }

    private fun refreshMixer() {
        val c1 = StreamEngine.camera1Id()
        if (c1 != mixCam1 && c1.isNotEmpty()) { mixCam1 = c1; fillMixSpinner() }
        else if (++mixTick % 4 == 0 && !StreamEngine.streaming) {      // pick up a USB camera plugged in or removed
            val now = try { StreamEngine.mixCandidates(applicationContext).joinToString(",") { it.id } + "|" + c1 } catch (_: Throwable) { mixSig }
            if (now != mixSig) fillMixSpinner()
        }
        val on = StreamEngine.mixCamId.isNotEmpty()
        val ready = StreamEngine.mixReady()
        val card = v<View>(R.id.mixCard)
        card.visibility = View.VISIBLE
        val pick = (v<Spinner>(R.id.mixCam).parent as View)
        val pickVis = if (mixIds.isNotEmpty() || on) View.VISIBLE else View.GONE
        if (pick.visibility != pickVis) pick.visibility = pickVis
        val prevBox = v<View>(R.id.mixPrevBox)
        val pv = if (on && ready) View.VISIBLE else View.GONE
        if (prevBox.visibility != pv) prevBox.visibility = pv
        val vis = if (on) View.VISIBLE else View.GONE
        v<View>(R.id.mixButtons).visibility = vis
        v<View>(R.id.mixControls).visibility = vis
        val b = StreamEngine.mixOnB
        v<TextView>(R.id.mixOnAir).text = "ON AIR: " + (if (b) "Camera 2" else "Camera 1")
        v<View>(R.id.mixBtn1).setBackgroundResource(if (!b) R.drawable.bg_btn_stop else R.drawable.bg_tile)
        v<View>(R.id.mixBtn2).setBackgroundResource(if (b) R.drawable.bg_btn_stop else R.drawable.bg_tile)
        val sb = v<SeekBar>(R.id.mixSeek)
        val lvl = (StreamEngine.mixLevel() * 100).toInt()
        if (!sb.isPressed && sb.progress != lvl) sb.progress = lvl
        v<TextView>(R.id.mixSeekLabel).text = "Manual blend: " + (if (lvl <= 2) "camera 1" else if (lvl >= 98) "camera 2" else "$lvl% camera 2")
        val load = StreamEngine.mixLoad()
        v<TextView>(R.id.mixStatus).text = when {
            !on && mixIds.isEmpty() -> "No second camera found. Plug a USB camera into the phone (OTG cable) and it will appear here within seconds. This phone cannot run its own front and back cameras together."
            !on -> "Camera 2 is off. Choose a camera above."
            StreamEngine.mixStatus.startsWith("Camera 2:") || StreamEngine.mixStatus.contains("could not") || StreamEngine.mixStatus.contains("must be") -> StreamEngine.mixStatus
            !ready -> "Camera 2 is starting..."
            else -> "Camera 2 ready. Picture work: %.0f ms per frame".format(load) + (if (load > 22f) " - busy, small preview paused" else "")
        }
    }

    private fun scrollInto(sv: ScrollView, target: View, tries: Int = 0) {
        if ((target.height == 0 || !target.isLaidOut || !sv.isLaidOut) && tries < 15) { ui.postDelayed({ scrollInto(sv, target, tries + 1) }, 80); return }
        val a = IntArray(2); val b = IntArray(2)
        target.getLocationOnScreen(a); sv.getLocationOnScreen(b)
        val dy = a[1] - b[1] - (12 * resources.displayMetrics.density).toInt()
        sv.smoothScrollBy(0, dy)
        // a short flash so the person sees which item was meant
        target.animate().cancel()
        target.animate().alpha(0.25f).setDuration(220).withEndAction { target.animate().alpha(1f).setDuration(220).withEndAction { target.animate().alpha(0.25f).setDuration(220).withEndAction { target.animate().alpha(1f).setDuration(220).start() }.start() }.start() }.start()
    }

    private fun goTo(p: Page, id: Int) {
        showPage(p)
        val sv = v<ScrollView>(if (p == Page.HOME) R.id.pageHome else R.id.pageSettings)
        ui.postDelayed({ val t = v<View>(id); if (t.visibility == View.VISIBLE) scrollInto(sv, t) }, 250)
    }

    private fun openLiveCard(thenId: Int) {
        if (v<View>(R.id.liveCard).visibility != View.VISIBLE) {
            if (StreamEngine.streaming) { toast("Stop streaming first to change the sending mode"); return }
            v<View>(R.id.obsLive).performClick()
        }
        goTo(Page.HOME, thenId)
    }

    private fun setupStudioPanel() {
        v<View>(R.id.tileSource).setOnClickListener { goTo(Page.SETTINGS, R.id.camera) }
        v<View>(R.id.tileGraphics).setOnClickListener { goTo(Page.HOME, R.id.secGraphics) }
        v<View>(R.id.tileBible).setOnClickListener { goTo(Page.HOME, R.id.secBible) }
        v<View>(R.id.tileMedia).setOnClickListener { goTo(Page.HOME, R.id.secFlyer) }
        v<View>(R.id.tileAudio).setOnClickListener { showPage(Page.AUDIO) }
        v<View>(R.id.tileRecs).setOnClickListener { showPage(Page.RECS) }
        v<View>(R.id.tileSched).setOnClickListener { openLiveCard(R.id.schedSet) }
        v<View>(R.id.tileProfiles).setOnClickListener { goTo(Page.HOME, R.id.profilesTitle) }
        v<View>(R.id.tileSettings).setOnClickListener { showPage(Page.SETTINGS) }
        v<View>(R.id.destSummary).setOnClickListener { openLiveCard(R.id.liveCard) }
    }

    private fun cameraCheck() {
        val sb = StringBuilder()
        try {
            val cm = getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            sb.append("Phone: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}\n")
            sb.append("Phone cameras: ${cm.cameraIdList.joinToString { it }}\n")
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val cc = cm.concurrentCameraIds
                sb.append(if (cc.isEmpty()) "Front + back at the same time: NOT supported on this phone.\n"
                           else "Front + back at the same time: supported (${cc.joinToString { it.joinToString("+") }}).\n")
            } else sb.append("Front + back at the same time: not supported (needs Android 11 or newer).\n")
        } catch (e: Throwable) { sb.append("Phone cameras: could not read (${e.message})\n") }
        try {
            val um = getSystemService(android.content.Context.USB_SERVICE) as android.hardware.usb.UsbManager
            val all = um.deviceList.values.toList()
            val vid = all.filter { d -> (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == 14 } }
            sb.append("\nUSB devices plugged in: ${all.size}\n")
            sb.append("USB cameras found: ${vid.size}\n")
            vid.forEachIndexed { i, d ->
                val perm = if (um.hasPermission(d)) "allowed" else "needs permission"
                sb.append("  ${i + 1}. ${d.productName ?: "USB camera"} (${d.deviceName}) - $perm\n")
            }
            val others = all.filter { it !in vid }
            if (others.isNotEmpty()) sb.append("Other USB devices (mics, hubs, storage): ${others.size}\n")
            sb.append("\n")
            sb.append(when {
                vid.size >= 2 -> "Two or more USB cameras are visible. Use a POWERED USB hub and 720p or MJPEG so they share the USB bandwidth.\n"
                vid.size == 1 -> "One USB camera is visible. For two, connect a powered hub with both cameras and run this check again.\n"
                else -> "No USB camera found. Plug it in through OTG (or a powered hub) and run this check again.\n"
            })
        } catch (e: Throwable) { sb.append("USB: could not read (${e.message})\n") }
        Diag.log("Camera check:\n$sb")
        AlertDialog.Builder(this).setTitle("Camera check").setMessage(sb.toString())
            .setPositiveButton("COPY") { _, _ ->
                (getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("camera check", sb.toString())); toast("Copied")
            }.setNegativeButton("CLOSE", null).show()
    }

    private fun moreMenu() {
        val items = arrayOf("Settings", "Event profiles", "Camera check (two cameras)", "About, help and support")
        AlertDialog.Builder(this).setTitle("More").setItems(items) { _, i ->
            when (i) { 0 -> showPage(Page.SETTINGS); 1 -> goTo(Page.HOME, R.id.profilesTitle); 2 -> cameraCheck(); else -> showPage(Page.ABOUT) }
        }.show()
    }

    private fun networkTypeText(): String = try {
        val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val c = cm.getNetworkCapabilities(cm.activeNetwork)
        when {
            c == null -> "Offline"
            c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Connected"
        }
    } catch (_: Throwable) { "-" }

    private fun refreshStudioStats() {
        val net = networkTypeText()
        val st = v<TextView>(R.id.statsState)
        if (!StreamEngine.streaming) {
            st.text = "Idle"; st.setTextColor(0xFFA9B2C4.toInt())
            v<TextView>(R.id.statNet).text = net
            v<TextView>(R.id.statBitrate).text = "-"; v<TextView>(R.id.statFps).text = "-"; v<TextView>(R.id.statDelay).text = "-"
        } else {
            val s = StreamEngine.stats()
            st.text = when (s.level) { 0 -> "Healthy"; 1 -> "Fair"; else -> "Poor" }
            st.setTextColor(when (s.level) { 0 -> 0xFF3DDC84.toInt(); 1 -> 0xFFFFB84A.toInt(); else -> 0xFFFF5252.toInt() })
            v<TextView>(R.id.statNet).text = net
            v<TextView>(R.id.statBitrate).text = "%.1f Mbps".format(s.kbps / 1000.0)
            v<TextView>(R.id.statFps).text = "%.0f".format(s.fps)
            v<TextView>(R.id.statDelay).text = if (s.delayMs >= 0) "%.1f s".format(s.delayMs / 1000.0) else "${s.queueMs} ms queue"
        }
        val on = dests.filter { it.enabled }
        v<TextView>(R.id.destSummaryTitle).text = "Live destinations (${on.size})"
        val stat = StreamEngine.rtmpStatuses()
        v<TextView>(R.id.destSummaryText).text = if (on.isEmpty()) "None switched on yet. Tap Manage to add YouTube, Facebook, TikTok and more."
            else on.joinToString("\n") { d -> (d.name.ifBlank { d.platform }) + (stat[d.id]?.let { " - $it" } ?: "") }
    }

    private fun refreshHealth() {
        try { refreshStudioStats() } catch (_: Throwable) { }
        try { refreshMixer() } catch (_: Throwable) { }
        val card = v<View>(R.id.healthCard)
        if (!StreamEngine.streaming) { card.visibility = View.GONE; return }
        card.visibility = View.VISIBLE
        val h = StreamEngine.health()
        val t = v<TextView>(R.id.healthTitle)
        t.text = (when (h.level) { 0 -> "● "; 1 -> "● "; else -> "● " }) + h.title
        t.setTextColor(when (h.level) { 0 -> 0xFF3DDC84.toInt(); 1 -> 0xFFFFB84A.toInt(); else -> 0xFFFF5252.toInt() })
        v<TextView>(R.id.healthBody).text = h.lines.joinToString("\n")
        val w = v<TextView>(R.id.healthWarn)
        w.text = h.warnings.joinToString("\n"); w.visibility = if (h.warnings.isEmpty()) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ broadcast destinations + schedule

    private var dests: List<Destinations0> = emptyList()
    private val destStatusViews = HashMap<String, TextView>()
    private var destSig = ""

    private fun setupLiveCard() {
        dests = Destinations.load(prefs)
        renderDests()
        v<View>(R.id.destAdd).setOnClickListener { addDestinationPicker() }
        v<View>(R.id.ytCreate).visibility = View.GONE; v<View>(R.id.fbCreate).visibility = View.GONE
        v<View>(R.id.btnGoLive).setOnClickListener { goLiveTap() }
        v<View>(R.id.uploadVid).setOnClickListener {
            if (Uploader.busy) { toast("An upload is already running"); return@setOnClickListener }
            try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("video/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 7711)
            } catch (e: Exception) { toast("No file picker found on this phone") }
        }
        v<View>(R.id.fbOpenLive).setOnClickListener { openFacebookLive() }
        v<View>(R.id.fbAccount).setOnClickListener { AlertDialog.Builder(this).setTitle("Facebook").setMessage("Sign out, or change the Facebook App ID / Client token?").setPositiveButton("Sign out") { _, _ -> FacebookApi.signOut(this); fbRefreshLabel() }.setNeutralButton("Change app ID") { _, _ -> fbAppDialog() }.setNegativeButton("Cancel", null).show() }
        fbRefreshLabel()
        refreshGoLive()
        v<View>(R.id.ytAccount).setOnClickListener { if (YouTubeApi.signedIn(this)) AlertDialog.Builder(this).setTitle("YouTube account").setMessage("Signed in. Sign out of YouTube in this app?").setPositiveButton("Sign out") { _, _ -> YouTubeApi.signOut(this); ytRefreshLabel() }.setNegativeButton("Cancel", null).show() }
        ytRefreshLabel()
        v<View>(R.id.schedSet).setOnClickListener { pickSchedule() }
        v<View>(R.id.schedClear).setOnClickListener { prefs.edit().remove("schedAt").apply(); toast("Schedule cleared") }
    }

    @Deprecated("simple video picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 7711 && resultCode == RESULT_OK) {
            val u = data?.data ?: return
            try { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            uploadDialog(u)
        }
    }

    private fun uploadDialog(uri: android.net.Uri) {
        val pad = dp(18)
        val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
        val name = try { contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } } catch (_: Exception) { null }
        val title = EditText(this).apply { hint = "Title"; setSingleLine(); setText((name ?: "My video").substringBeforeLast('.')) }
        val desc = EditText(this).apply { hint = "Description (optional)" }
        val yt = CheckBox(this).apply { text = "YouTube" + if (YouTubeApi.signedIn(context)) " (" + YouTubeApi.activeName(context) + ")" else " (sign in first)"; isChecked = YouTubeApi.signedIn(context) }
        val fb = CheckBox(this).apply { text = "Facebook Page" + if (FacebookApi.signedIn(context)) "" else " (sign in first)"; isChecked = false }
        val priv = Spinner(this).apply { adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, listOf("Public", "Unlisted", "Private")) }
        var at = 0L
        val sch = TextView(this).apply { text = "Publish: right away (tap to schedule)"; textSize = 13f; setPadding(0, dp(12), 0, dp(4)); setTextColor(ContextCompat.getColor(context, R.color.blue)); setTypeface(typeface, android.graphics.Typeface.BOLD) }
        sch.setOnClickListener {
            val now = java.util.Calendar.getInstance()
            android.app.DatePickerDialog(this, { _, y, m, d ->
                android.app.TimePickerDialog(this, { _, hh, mm ->
                    val c = java.util.Calendar.getInstance().apply { set(y, m, d, hh, mm, 0); set(java.util.Calendar.MILLISECOND, 0) }
                    at = c.timeInMillis
                    sch.text = "Publish: " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(c.time) + " (tap to change)"
                }, now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE), true).show()
            }, now.get(java.util.Calendar.YEAR), now.get(java.util.Calendar.MONTH), now.get(java.util.Calendar.DAY_OF_MONTH)).show()
        }
        lay.addView(title); lay.addView(desc); lay.addView(yt); lay.addView(fb); lay.addView(priv); lay.addView(sch)
        AlertDialog.Builder(this).setTitle("Upload recorded video").setView(ScrollView(this).apply { addView(lay) })
            .setPositiveButton("Upload") { _, _ ->
                val t = title.text.toString().trim().ifEmpty { "My video" }
                val publishAt = if (at > System.currentTimeMillis() + 60000) at else 0L
                val pr = listOf("public", "unlisted", "private")[priv.selectedItemPosition]
                if (!yt.isChecked && !fb.isChecked) { toast("Tick YouTube or Facebook, or use Share"); return@setPositiveButton }
                if (yt.isChecked && !YouTubeApi.signedIn(this)) { toast("Sign in to YouTube first (+ ADD DESTINATION > YouTube > Connect)"); return@setPositiveButton }
                if (fb.isChecked && !FacebookApi.signedIn(this)) { toast("Sign in to Facebook first (+ ADD DESTINATION > Facebook > Connect)"); return@setPositiveButton }
                if (fb.isChecked && publishAt > 0 && (publishAt < System.currentTimeMillis() + 11 * 60000L || publishAt > System.currentTimeMillis() + 29 * 86400000L)) {
                    toast("Facebook schedules between 10 minutes and 30 days ahead"); return@setPositiveButton
                }
                if (fb.isChecked) {
                    Thread {
                        try {
                            val pgs = FacebookApi.pages(this)
                            runOnUiThread {
                                if (pgs.isEmpty()) toast("No Facebook Page found")
                                else AlertDialog.Builder(this).setTitle("Upload to which Page?").setItems(pgs.map { it.name }.toTypedArray()) { _, i ->
                                    Uploader.start(this, Uploader.Job(uri, t, desc.text.toString().trim(), yt.isChecked, pr, pgs[i], publishAt)); toast("Upload started - you can leave the app")
                                }.setNegativeButton("Cancel", null).show()
                            }
                        } catch (e: Exception) { runOnUiThread { toast(e.message ?: "Facebook error") } }
                    }.start()
                } else {
                    Uploader.start(this, Uploader.Job(uri, t, desc.text.toString().trim(), true, pr, null, publishAt)); toast("Upload started - you can leave the app")
                }
            }
            .setNeutralButton("Share to Instagram / TikTok") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).setType("video/*").putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_TEXT, title.text.toString()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(send, "Share video to..."))
            }
            .setNegativeButton("Cancel", null).show()
    }

    private var fbPage: FacebookApi.Page? = null
    @Volatile private var fbPolling = false

    private fun fbRefreshLabel() {
        v<TextView>(R.id.fbAccount).text = if (FacebookApi.signedIn(this)) "Facebook: " + FacebookApi.activeName(this).ifBlank { "signed in" } + " (tap here for options). Pages work fully; profile needs Meta approval." else "Facebook: not signed in. Tap + ADD DESTINATION > Facebook > Connect (Pages only)."
    }

    private fun openFacebookLive() {
        toast("Facebook Live: choose 'Streaming software', copy the URL and key, paste them in a destination, then press Go Live there")
        openInBrowser("https://www.facebook.com/live/producer")
    }

    private fun fbStart() {
        if (StreamEngine.streaming) { toast("Stop streaming first"); return }
        if (FacebookApi.appId(this).isBlank() || FacebookApi.clientToken(this).isBlank()) { fbAppDialog(); return }
        val names = FacebookApi.savedNames(this)
        if (names.isEmpty()) { if (!FacebookApi.signedIn(this)) fbSignIn() else fbPickPage(); return }
        val items = names.map { (if (it == FacebookApi.activeName(this)) "✓ " else "") + it } + listOf("+ Add another account")
        AlertDialog.Builder(this).setTitle("Facebook account").setItems(items.toTypedArray()) { _, i ->
            if (i < names.size) { FacebookApi.activate(this, i); fbRefreshLabel(); if (FacebookApi.signedIn(this)) fbPickPage() else fbSignIn() }
            else fbSignIn()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun fbAppDialog() {
        if (FacebookApi.hasBuiltIn(this)) { fbStart(); return }
        val pad = dp(18)
        val id = EditText(this).apply { hint = "App ID"; setSingleLine(); setText(FacebookApi.appId(context)) }
        val tk = EditText(this).apply { hint = "Client token"; setSingleLine(); setText(FacebookApi.clientToken(context)) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0); addView(id); addView(tk) }
        AlertDialog.Builder(this).setTitle("Facebook app").setMessage("Paste the App ID and Client token from your Facebook developer app (see FACEBOOK_SETUP.md). Once only.").setView(box)
            .setPositiveButton("Save") { _, _ -> FacebookApi.setApp(this, id.text.toString(), tk.text.toString()); if (id.text.isNotBlank() && tk.text.isNotBlank()) fbStart() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun fbSignIn() {
        Thread {
            try {
                var cur = FacebookApi.requestCode(this)
                fbPolling = true
                runOnUiThread {
                    val pad = dp(20)
                    val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
                    val steps = TextView(this).apply { text = "1. Tap OPEN FACEBOOK (or go to facebook.com/device on any phone or computer).\n2. Log in and enter this code (tap COPY CODE first):"; textSize = 14f }
                    val codeTv = TextView(this).apply { text = cur.userCode; textSize = 32f; setTypeface(typeface, android.graphics.Typeface.BOLD); setTextIsSelectable(true); setPadding(0, dp(14), 0, dp(14)); letterSpacing = 0.12f }
                    val tail = TextView(this).apply { text = "3. Approve, then come back here. This window closes by itself. The code renews automatically if you take longer."; textSize = 14f }
                    lay.addView(steps); lay.addView(codeTv); lay.addView(tail)
                    val d = AlertDialog.Builder(this).setTitle("Sign in to Facebook").setView(lay)
                        .setPositiveButton("OPEN FACEBOOK") { _, _ -> }
                        .setNeutralButton("COPY CODE") { _, _ -> }
                        .setNegativeButton("Cancel") { _, _ -> fbPolling = false }
                        .setOnCancelListener { fbPolling = false }.create()
                    fun copy() { (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("code", cur.userCode)); toast("Code copied: " + cur.userCode) }
                    d.setOnShowListener {
                        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { copy(); openInBrowser(cur.url) }
                        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { copy() }      // does not close the window
                    }
                    d.show()
                    copy(); openInBrowser(cur.url + (if (cur.url.contains("?")) "&" else "?") + "user_code=" + cur.userCode)      // opens Facebook with the code ready
                    Thread {
                        var end = System.currentTimeMillis() + cur.expires * 1000L - 25000L
                        var netFails = 0
                        try {
                            while (fbPolling) {
                                Thread.sleep(maxOf(cur.interval, 5) * 1000L)
                                if (!fbPolling) break
                                if (System.currentTimeMillis() >= end) {          // code about to expire: get a fresh one and show it
                                    cur = FacebookApi.requestCode(this)
                                    end = System.currentTimeMillis() + cur.expires * 1000L - 25000L
                                    runOnUiThread { codeTv.text = cur.userCode }
                                    continue
                                }
                                val got = try { FacebookApi.poll(this, cur.code).also { netFails = 0 } }
                                    catch (e: java.io.IOException) { if (++netFails >= 15) throw Exception("No internet connection to Facebook. Check the phone's data / Wi-Fi and try again."); false }
                                if (got) { fbPolling = false; runOnUiThread { d.dismiss(); fbRefreshLabel(); fbPickPage() }; return@Thread }
                            }
                        } catch (e: Exception) { fbPolling = false; runOnUiThread { d.dismiss(); AlertDialog.Builder(this).setTitle("Facebook sign-in").setMessage(e.message).setPositiveButton("OK", null).show() } }
                    }.start()
                }
            } catch (e: Exception) { runOnUiThread { AlertDialog.Builder(this).setTitle("Facebook sign-in").setMessage(e.message ?: "Failed").setPositiveButton("OK", null).show() } }
        }.start()
    }

    private fun fbPickPage() {
        Thread {
            try {
                val pgs = FacebookApi.pages(this)
                runOnUiThread {
                    if (pgs.isEmpty()) { fbNoPage(); return@runOnUiThread }
                    AlertDialog.Builder(this).setTitle("Go live on...").setItems((pgs.map { it.name } + listOf("My personal profile")).toTypedArray()) { _, i -> fbPage = if (i < pgs.size) pgs[i] else FacebookApi.profile(this); fbCreateDialog() }.setNegativeButton("Cancel", null).show()
                }
            } catch (e: Exception) { runOnUiThread { FacebookApi.signOut(this); fbRefreshLabel(); AlertDialog.Builder(this).setTitle("Facebook").setMessage((e.message ?: "Failed") + "\n\nTap the Facebook button to sign in again.").setPositiveButton("OK", null).show() } }
        }.start()
    }

    /** Signed in, but Facebook lists no Pages: show what was granted and offer the Page-number fallback. */
    private fun fbNoPage() {
        Thread {
            val perms = FacebookApi.permissions(this)
            runOnUiThread {
                val missing = !perms.contains("pages_show_list: granted")
                AlertDialog.Builder(this).setTitle("Signed in, but no Facebook Page found")
                    .setMessage((if (missing) "You signed in, but Facebook did NOT give this app the right to list your Pages (pages_show_list). " else "Facebook lists no Page for this account. Only Pages where you have FULL CONTROL (admin) work. ") +
                        "\n\nWhat Facebook granted:\n$perms\n\nYou can still continue: tap PAGE NUMBER (Facebook Page > About > Page transparency > Page ID).")
                    .setPositiveButton("MY PROFILE") { _, _ -> fbPage = FacebookApi.profile(this); fbCreateDialog() }
                    .setNeutralButton("PAGE NUMBER") { _, _ ->
                        val et = EditText(this).apply { hint = "Page ID (digits)"; inputType = android.text.InputType.TYPE_CLASS_NUMBER }
                        AlertDialog.Builder(this).setTitle("Facebook Page number").setView(et)
                            .setPositiveButton("Use this Page") { _, _ ->
                                Thread {
                                    try { val pg = FacebookApi.pageById(this, et.text.toString()); runOnUiThread { fbPage = pg; fbCreateDialog() } }
                                    catch (e: Exception) { runOnUiThread { AlertDialog.Builder(this).setTitle("Facebook").setMessage(e.message).setPositiveButton("OK", null).show() } }
                                }.start()
                            }.setNegativeButton("Cancel", null).show()
                    }
                    .setNegativeButton("Close", null).show()
            }
        }.start()
    }

    private fun fbCreateDialog() {
        val pg = fbPage ?: return
        val pad = dp(18)
        val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
        val title = EditText(this).apply { hint = "Title"; setSingleLine() }
        val desc = EditText(this).apply { hint = "Description (optional)" }
        var startAt = 0L
        val when_ = TextView(this).apply { text = "Starts: now (tap to schedule for later)"; textSize = 13f; setPadding(0, dp(12), 0, dp(4)); setTextColor(ContextCompat.getColor(context, R.color.blue)); setTypeface(typeface, android.graphics.Typeface.BOLD) }
        when_.setOnClickListener {
            val now = java.util.Calendar.getInstance()
            android.app.DatePickerDialog(this, { _, y, m, d ->
                android.app.TimePickerDialog(this, { _, hh, mm ->
                    val c = java.util.Calendar.getInstance().apply { set(y, m, d, hh, mm, 0); set(java.util.Calendar.MILLISECOND, 0) }
                    startAt = c.timeInMillis
                    when_.text = "Starts: " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(c.time) + " (tap to change)"
                }, now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE), true).show()
            }, now.get(java.util.Calendar.YEAR), now.get(java.util.Calendar.MONTH), now.get(java.util.Calendar.DAY_OF_MONTH)).show()
        }
        val auto = CheckBox(this).apply { text = "Go live automatically when video arrives (no need to tap GO LIVE)"; isChecked = false }
        lay.addView(title); lay.addView(desc); lay.addView(when_); lay.addView(auto)
        AlertDialog.Builder(this).setTitle("Create Facebook live on ${pg.name}").setView(lay)
            .setPositiveButton("Create") { _, _ ->
                val t = title.text.toString().trim().ifEmpty { "Live stream" }
                toast("Creating your live video on Facebook...")
                Thread {
                    try {
                        val r = FacebookApi.create(pg, t, desc.text.toString().trim(), startAt, auto.isChecked)
                        runOnUiThread {
                            if (auto.isChecked && startAt <= System.currentTimeMillis() + 60000) prefs.edit().putBoolean("glLive", true).putBoolean("glArmed", true).apply()
                            refreshGoLive()
                            dests = dests + Destinations0(java.util.UUID.randomUUID().toString().take(8), "Facebook", t + " (" + pg.name + ")", r.server, r.key, true, "fb:" + r.id + ":" + pg.token)
                            Destinations.save(prefs, dests); renderDests(); applyDestsLive()
                            prefs.edit().putString("fbLink_${r.id}", r.link).apply()
                            AlertDialog.Builder(this).setTitle("Your Facebook live is ready").setMessage("\"$t\" was created on ${pg.name} and added to your destinations with its stream key.\n\nPress START STREAMING, then GO LIVE.\n\nShare link:\n${r.link}").setPositiveButton("SHARE LINK") { _, _ -> shareLink(t, r.link) }.setNeutralButton("COPY LINK") { _, _ -> copyLink(r.link) }.setNegativeButton("OK", null).show()
                        }
                    } catch (e: Exception) { runOnUiThread {
                        val prof = pg.id == "me"
                        val b = AlertDialog.Builder(this).setTitle("Could not create the live video")
                            .setMessage((e.message ?: "Unknown error") + if (prof) "\n\nFacebook has not allowed this app to go live on personal profiles yet (it needs Meta's approval). For now, tap OPEN FACEBOOK LIVE to get a stream key, paste it in a destination, and press Go Live on Facebook." else "")
                            .setPositiveButton("OK", null)
                        if (prof) b.setNeutralButton("OPEN FACEBOOK LIVE") { _, _ -> openFacebookLive() }
                        b.show() } }
                }.start()
            }.setNegativeButton("Cancel", null).show()
    }

    // ---- GO LIVE / END from the phone (YouTube and Facebook events made by the app)
    private var glBusy = false
    private fun glLive() = prefs.getBoolean("glLive", false)

    // ---- "YOU ARE LIVE" countdown (only on this phone's screen, never in the stream)
    private var bannerGen = 0
    private var wasStreaming = false
    private var wasRecording = false
    private var stateSynced = false
    private fun hideLiveBanner() { bannerGen++; v<TextView>(R.id.liveCount).visibility = View.GONE }

    /** One "is this destination really live yet?" check per YouTube / Facebook event made by the app. Background thread only. */
    private fun liveCheckers(managed: List<Destinations0>): List<() -> Boolean> = managed.mapNotNull { d ->
        val pr = d.ref.split(":", limit = 3)
        when (pr[0]) {
            "yt" -> { { try { YouTubeApi.lifeCycle(this, pr[1]).let { it == "live" || it == "liveStarting" } } catch (_: Exception) { false } } }
            "fb" -> { { try { FacebookApi.status(pr[1], pr[2]) == "LIVE" } catch (_: Exception) { false } } }
            else -> null
        }
    }

    /** Waits (up to 2 minutes) until every check says live. Returns false if streaming stopped or the generation changed. */
    private fun waitLive(checks: List<() -> Boolean>, my: Int): Boolean {
        var waited = 0
        while (my == bannerGen && StreamEngine.streaming && waited < 120000) {
            if (checks.all { it() }) return true
            Thread.sleep(3000); waited += 3000
        }
        return false
    }

    /**
     * Pressed GO LIVE: 7..1 on screen straight away while the platforms are told to go live (state: 0 working, 1 done, 2 failed),
     * then "YOU ARE LIVE" only once YouTube / Facebook say the broadcast is really live.
     */
    private fun liveCountdown(checks: List<() -> Boolean>, state: java.util.concurrent.atomic.AtomicInteger) {
        val my = ++bannerGen
        val tv = v<TextView>(R.id.liveCount)
        tv.visibility = View.VISIBLE
        fun finish() {
            if (my != bannerGen) return
            if (state.get() == 2 || !StreamEngine.streaming) { hideLiveBanner(); return }
            tv.setBackgroundResource(R.drawable.bg_badge); tv.textSize = 22f
            tv.text = "Going live…\nwaiting for the platform"
            Thread {
                var waited = 0
                while (my == bannerGen && state.get() == 0 && waited < 120000) { Thread.sleep(300); waited += 300 }
                val ok = my == bannerGen && state.get() == 1 && waitLive(checks, my)
                ui.post {
                    if (my != bannerGen) return@post
                    if (ok) showLiveNow()
                    else if (state.get() == 2 || !StreamEngine.streaming) hideLiveBanner()
                    else { tv.text = "Video is sending, but the platform has not\nshown the broadcast as live yet.\nCheck YouTube Studio / Facebook."; ui.postDelayed({ if (my == bannerGen) hideLiveBanner() }, 7000) }
                }
            }.start()
        }
        fun step(n: Int) {
            if (my != bannerGen) return
            if (!StreamEngine.streaming) { hideLiveBanner(); return }
            if (state.get() == 2) { hideLiveBanner(); return }
            if (n > 0) {
                tv.setBackgroundResource(R.drawable.bg_badge); tv.textSize = 26f
                tv.text = "GOING LIVE IN\n" + n
                ui.postDelayed({ step(n - 1) }, 1000)
            } else finish()
        }
        step(7)
    }

    private fun showLiveNow() {
        val tv = v<TextView>(R.id.liveCount)
        val my = bannerGen
        tv.visibility = View.VISIBLE
        tv.setBackgroundResource(R.drawable.bg_btn_green); tv.textSize = 30f
        tv.text = "● YOU ARE LIVE"
        ui.postDelayed({ if (my == bannerGen) hideLiveBanner() }, 5000)
    }

    /** Events set to "go live automatically": nothing is shown at START STREAMING; "YOU ARE LIVE" appears when the platform confirms. */
    private fun onStreamStarted() {
        val managed = dests.filter { it.enabled && it.ref.isNotEmpty() }
        val auto = managed.isNotEmpty() && glLive() && prefs.getBoolean("glArmed", false)
        // pre-recorded video: an event that is already set to go live starts the video now; otherwise it waits for GO LIVE / PLAY VIDEO NOW
        if (StreamEngine.cfg.cameraId == FileMedia.ID && (auto || prefs.getBoolean("fileAutoPlay", false))) ui.postDelayed({ StreamEngine.playFile(); refreshPlayBtn() }, 1500)
        if (!auto) return
        val checks = liveCheckers(managed)
        val my = ++bannerGen
        Thread { if (waitLive(checks, my)) ui.post { if (my == bannerGen) showLiveNow() } }.start()
    }

    private fun refreshGoLive() {
        refreshPlayBtn()
        if (StreamEngine.streaming && prefs.getBoolean("glArmed", false)) prefs.edit().putBoolean("glArmed", false).apply()
        val armed = prefs.getBoolean("glArmed", false) && glLive()
        val live = glLive() && !armed
        v<View>(R.id.btnGoLive).setBackgroundResource(if (live) R.drawable.bg_btn_green else R.drawable.bg_btn_purple)
        v<TextView>(R.id.btnGoLiveText).text = if (glBusy) "PLEASE WAIT..." else if (armed) "READY - goes live when you press START" else if (live) "LIVE - TAP TO END BROADCAST" else "GO LIVE (YouTube / Facebook)"
    }

    private fun goLiveTap() {
        if (glBusy) return
        val managed = dests.filter { it.enabled && it.ref.isNotEmpty() }
        if (managed.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Nothing to take live").setMessage(if (dests.any { it.enabled && it.platform.contains("Facebook", true) }) "This Facebook destination uses a stream key. Facebook itself only starts a key-based video when you press Go Live on Facebook, and no app can press it for you.\n\nTo go live from this app on a Facebook PAGE: tap + ADD DESTINATION > Facebook, sign in, pick the Page, then press START STREAMING and GO LIVE here.\n\n(Facebook does not allow apps to go live on personal profiles or groups. For those, press Go Live on Facebook.)" else "This button controls YouTube and Facebook events made with the CREATE buttons in the Live card. Other destinations (custom RTMP, Instagram, TikTok) go live by themselves as soon as video arrives.").setPositiveButton("OK", null).show(); return
        }
        val ending = glLive()
        if (!ending && !StreamEngine.streaming) { toast("Press START STREAMING first, wait a few seconds, then GO LIVE"); return }
        glBusy = true; refreshGoLive()
        val state = java.util.concurrent.atomic.AtomicInteger(0)
        if (ending) hideLiveBanner() else liveCountdown(liveCheckers(managed), state)
        Thread {
            val problems = ArrayList<String>()
            for (d in managed) {
                val nm = d.name.ifBlank { d.platform }
                try {
                    val pr = d.ref.split(":", limit = 3)
                    if (pr[0] == "yt") {
                        var tries = 0
                        while (true) {
                            try { YouTubeApi.transition(this, pr[1], if (ending) "complete" else "live"); break }
                            catch (e: Exception) { if (ending || e is YouTubeApi.Permanent || ++tries >= 6) throw e; Thread.sleep(5000) }   // YouTube needs a few seconds of video first
                        }
                    } else if (pr[0] == "fb") {
                        if (ending) FacebookApi.end(pr[1], pr[2]) else FacebookApi.goLive(pr[1], pr[2])
                    }
                } catch (e: Exception) { problems.add("$nm: ${e.message}") }
            }
            state.set(if (problems.isEmpty()) 1 else 2)
            if (!ending && problems.size < managed.size) StreamEngine.playFile()        // pre-recorded video: starts from the first second the moment you are live
            runOnUiThread {
                glBusy = false
                if (problems.size < managed.size) prefs.edit().putBoolean("glLive", !ending).putBoolean("glArmed", false).apply()
                refreshGoLive()
                if (problems.isNotEmpty()) AlertDialog.Builder(this).setTitle(if (ending) "Could not end everything" else "Could not go live everywhere").setMessage(problems.joinToString("\n\n")).setPositiveButton("OK", null).show()
                else if (ending) { toast("Broadcast ended"); hideLiveBanner() }
            }
        }.start()
    }

    private fun ytRefreshLabel() {
        v<TextView>(R.id.ytAccount).text = if (YouTubeApi.signedIn(this)) "YouTube: " + YouTubeApi.activeName(this).ifBlank { "signed in" } + " (tap here to sign out)" else "YouTube: not signed in. Tap + ADD DESTINATION > YouTube > Connect."
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val r = intent.getStringExtra("ytResult") ?: return
        intent.removeExtra("ytResult")
        ytRefreshLabel()
        if (r == "ok") ytCreateDialog() else AlertDialog.Builder(this).setTitle("YouTube sign-in").setMessage(r).setPositiveButton("OK", null).show()
    }

    private fun ytStart() {
        if (StreamEngine.streaming) { toast("Stop streaming first"); return }
        if (YouTubeApi.clientId(this).isBlank()) { ytClientIdDialog(); return }
        if (!YouTubeApi.signedIn(this)) {
            AlertDialog.Builder(this).setTitle("Sign in to YouTube")
                .setMessage("The browser opens Google's sign-in. Choose your account. If Google shows 'unverified app', tap Advanced > Continue - it is your own app. Then you come straight back here.")
                .setPositiveButton("Sign in") { _, _ -> YouTubeApi.startSignIn(this) }
                .apply { if (!YouTubeApi.hasBuiltIn(this@MainActivity)) setNeutralButton("Change Client ID") { _, _ -> ytClientIdDialog() } }
                .setNegativeButton("Cancel", null).show()
        } else ytCreateDialog()
    }

    /** Several saved channels: pick which one to use, or add another. */
    private fun ytChoose() {
        val names = YouTubeApi.savedNames(this)
        if (names.isEmpty()) { ytStart(); return }
        val items = names.map { (if (it == YouTubeApi.activeName(this)) "✓ " else "") + it } + listOf("+ Add another channel", "Change Client ID")
        AlertDialog.Builder(this).setTitle("YouTube channel").setItems(items.toTypedArray()) { _, i ->
            when {
                i < names.size -> { YouTubeApi.activate(this, i); ytRefreshLabel(); ytCreateDialog() }
                i == names.size -> YouTubeApi.startSignIn(this)
                else -> ytClientIdDialog()
            }
        }.setNegativeButton("Cancel", null).show()
    }

    private fun ytClientIdDialog() {
        val e = EditText(this).apply { hint = "xxxx.apps.googleusercontent.com"; setSingleLine(); setText(YouTubeApi.clientId(context)) }
        val box = LinearLayout(this).apply { setPadding(dp(18), dp(8), dp(18), 0); addView(e, LinearLayout.LayoutParams(-1, -2)) }
        AlertDialog.Builder(this).setTitle("Google Client ID").setMessage("Paste the Client ID from your Google Cloud project (Android type). You only do this once.").setView(box)
            .setPositiveButton("Save") { _, _ ->
                val t = e.text.toString().trim()
                if (!t.endsWith(".apps.googleusercontent.com")) toast("That is not a Google Client ID. It must end with .apps.googleusercontent.com")
                else { YouTubeApi.setClientId(this, t); ytStart() }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun ytCreateDialog() {
        val pad = dp(18)
        val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
        val title = EditText(this).apply { hint = "Event title"; setSingleLine() }
        val desc = EditText(this).apply { hint = "Description (optional)" }
        val priv = Spinner(this).apply { adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, listOf("Public", "Unlisted", "Private")) }
        var startAt = 0L
        val when_ = TextView(this).apply { text = "Starts: now (tap to schedule for later)"; textSize = 13f; setPadding(0, dp(12), 0, dp(4)); setTextColor(ContextCompat.getColor(context, R.color.blue)); setTypeface(typeface, android.graphics.Typeface.BOLD) }
        when_.setOnClickListener {
            val now = java.util.Calendar.getInstance()
            android.app.DatePickerDialog(this, { _, y, m, d ->
                android.app.TimePickerDialog(this, { _, hh, mm ->
                    val c = java.util.Calendar.getInstance().apply { set(y, m, d, hh, mm, 0); set(java.util.Calendar.MILLISECOND, 0) }
                    startAt = c.timeInMillis
                    when_.text = "Starts: " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(c.time) + " (tap to change)"
                }, now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE), true).show()
            }, now.get(java.util.Calendar.YEAR), now.get(java.util.Calendar.MONTH), now.get(java.util.Calendar.DAY_OF_MONTH)).show()
        }
        val auto = CheckBox(this).apply { text = "Go live automatically when video arrives (no need to tap GO LIVE)"; isChecked = false }
        lay.addView(title); lay.addView(desc); lay.addView(priv); lay.addView(when_); lay.addView(auto)
        AlertDialog.Builder(this).setTitle("Create YouTube live event").setView(lay)
            .setPositiveButton("Create") { _, _ ->
                val t = title.text.toString().trim().ifEmpty { "Live stream" }
                val pr = listOf("public", "unlisted", "private")[priv.selectedItemPosition]
                toast("Creating your event on YouTube...")
                Thread {
                    try {
                        val r = YouTubeApi.create(this, t, desc.text.toString().trim(), pr, startAt, auto.isChecked)
                        runOnUiThread {
                            if (auto.isChecked) prefs.edit().putBoolean("glLive", true).putBoolean("glArmed", true).apply()
                            refreshGoLive()
                            dests = dests + Destinations0(java.util.UUID.randomUUID().toString().take(8), "YouTube", t, r.server, r.key, true, "yt:" + r.watchId)
                            Destinations.save(prefs, dests); renderDests(); applyDestsLive()
                            AlertDialog.Builder(this).setTitle("Your YouTube event is ready")
                                .setMessage("\"$t\" was created and added to your destinations with its stream key.\n\nPress Start streaming here when you are ready - YouTube goes live automatically once it receives the video.\n\nShare link:\nhttps://www.youtube.com/watch?v=${r.watchId}")
                                .setPositiveButton("SHARE LINK") { _, _ -> shareLink(t, "https://www.youtube.com/watch?v=${r.watchId}") }
                                .setNeutralButton("COPY LINK") { _, _ -> copyLink("https://www.youtube.com/watch?v=${r.watchId}") }
                                .setNegativeButton("OK", null).show()
                        }
                    } catch (e: Exception) { runOnUiThread { AlertDialog.Builder(this).setTitle("Could not create the event").setMessage(e.message ?: "Unknown error").setPositiveButton("OK", null).show() } }
                }.start()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun shareLink(title: String, link: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, "$title\n$link")
        startActivity(Intent.createChooser(send, "Share live link"))
    }

    private fun copyLink(link: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("link", link))
        toast("Link copied")
    }

    /** The public link of an event made by the app (YouTube / Facebook). Gives null for plain stream-key destinations. */
    private fun eventLink(d: Destinations0, cb: (String?) -> Unit) {
        val pr = d.ref.split(":", limit = 3)
        when (pr[0]) {
            "yt" -> cb("https://www.youtube.com/watch?v=${pr[1]}")
            "fb" -> {
                val c = prefs.getString("fbLink_${pr[1]}", null)
                if (c != null) cb(c) else Thread {
                    val l = FacebookApi.permalink(pr[1], pr.getOrElse(2) { "" })
                    prefs.edit().putString("fbLink_${pr[1]}", l).apply(); ui.post { cb(l) }
                }.start()
            }
            else -> cb(null)
        }
    }

    /** Share link of a destination: automatic for events made in the app, or a link you paste once for stream-key destinations. */
    private fun shareDest(d: Destinations0) {
        val saved = prefs.getString("destLink_${d.id}", null)
        if (saved.isNullOrBlank() && d.ref.isNotEmpty()) {
            eventLink(d) { l -> if (l.isNullOrBlank()) askLink(d) else showShare(d, l) }
        } else if (saved.isNullOrBlank()) askLink(d) else showShare(d, saved)
    }
    private fun showShare(d: Destinations0, l: String) {
        AlertDialog.Builder(this).setTitle("Share: " + d.name.ifBlank { d.platform }).setMessage(l)
            .setPositiveButton("SHARE") { _, _ -> shareLink(d.name, l) }.setNeutralButton("COPY") { _, _ -> copyLink(l) }
            .setNegativeButton("Close", null).show()
    }
    private fun askLink(d: Destinations0) {
        val et = EditText(this).apply { hint = "Paste the link of your live / event"; setSingleLine() }
        val pad = dp(18)
        val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0); addView(et) }
        AlertDialog.Builder(this).setTitle("Share link").setMessage("With a stream key, ${d.platform} does not tell the app the viewing link. Copy it from ${d.platform} (your scheduled live or event page), paste it here once, and it is saved for sharing.")
            .setView(lay)
            .setPositiveButton("SAVE") { _, _ ->
                val l = et.text.toString().trim()
                if (l.startsWith("http")) { prefs.edit().putString("destLink_${d.id}", l).apply(); showShare(d, l) } else toast("That is not a link")
            }.setNeutralButton("PASTE") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val t = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                if (t.startsWith("http")) { prefs.edit().putString("destLink_${d.id}", t).apply(); showShare(d, t) } else toast("Clipboard has no link")
            }.setNegativeButton("Cancel", null).show()
    }

    private fun renderDests() {
        val box = v<LinearLayout>(R.id.destList)
        box.removeAllViews(); destStatusViews.clear()
        if (dests.isEmpty()) {
            box.addView(TextView(this).apply { text = "No destinations yet. Tap + ADD DESTINATION."; setTextColor(ContextCompat.getColor(context, R.color.text_secondary)); textSize = 13f; setPadding(0, dp(8), 0, dp(8)) })
        }
        for (d in dests) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)); isClickable = true }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
            col.addView(TextView(this).apply { text = d.name.ifBlank { d.platform }; setTextColor(ContextCompat.getColor(context, R.color.text_primary)); textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD) })
            val st = TextView(this).apply { text = d.platform + (if (d.key.isBlank()) "  •  key missing" else "  •  ready"); setTextColor(ContextCompat.getColor(context, R.color.text_secondary)); textSize = 12f }
            col.addView(st); destStatusViews[d.id] = st
            val sw = Switch(this).apply { isChecked = d.enabled }
            sw.setOnCheckedChangeListener { _, on ->
                dests = dests.map { if (it.id == d.id) it.copy(enabled = on) else it }; Destinations.save(prefs, dests); applyDestsLive()
            }
            row.addView(col)
            row.addView(TextView(this).apply {
                text = "SHARE LINK"; textSize = 12f; setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, R.color.blue)); setPadding(dp(10), dp(10), dp(14), dp(10))
                setOnClickListener { shareDest(d) }
            })
            row.addView(sw)
            row.setOnClickListener { editDest(d) }
            box.addView(row)
        }
    }

    /** While live: adds / removes the changed destinations on the running stream without stopping it. */
    private fun applyDestsLive() {
        if (!StreamEngine.streaming) return
        val t = Destinations.targets(dests)
        val ok = try { StreamEngine.syncDestinations(t) } catch (_: Throwable) { false }
        if (ok) toast("Destinations updated - still live") else toast("Saved. Applies next time you go live")
    }

    /** + ADD DESTINATION: pick a platform. YouTube and Facebook can sign in; everything else takes a server and key. */
    private fun addDestinationPicker() {
        val items = arrayOf("YouTube", "Facebook", "Instagram", "TikTok", "Twitch", "Kick", "Custom RTMP", "Where do I find a stream key?")
        AlertDialog.Builder(this).setTitle("Add a platform").setItems(items) { _, i ->
            when (i) {
                0 -> AlertDialog.Builder(this).setTitle("YouTube").setItems(arrayOf("Connect YouTube (sign in)", "YouTube custom RTMP (server + key)")) { _, k ->
                        if (k == 0) { if (YouTubeApi.clientId(this).isNotBlank() && YouTubeApi.savedNames(this).isNotEmpty()) ytChoose() else ytStart() } else editDest(null, "YouTube")
                    }.setNegativeButton("Cancel", null).show()
                1 -> AlertDialog.Builder(this).setTitle("Facebook").setItems(arrayOf("Facebook PAGE - sign in (one-tap Go Live)", "Facebook PROFILE / GROUP / PAGE - stream key")) { _, k ->
                        if (k == 0) fbStart() else editDest(null, "Facebook")
                    }.setNegativeButton("Cancel", null).show()
                2, 3, 4, 5 -> editDest(null, items[i])
                6 -> editDest(null, Destinations.PLATFORMS.last())
                else -> AlertDialog.Builder(this).setTitle("Find a stream key for...").setItems(Destinations.PLATFORMS.toTypedArray()) { _, k -> guideToKey(Destinations.PLATFORMS[k]) }
                    .setNegativeButton("Cancel", null).show()
            }
        }.setNegativeButton("Cancel", null).show()
    }

    private fun editDest(old: Destinations0?, startPlatform: String? = null) {
        val pad = dp(18)
        val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
        val plat = Spinner(this).apply { adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, Destinations.PLATFORMS) }
        val name = EditText(this).apply { hint = "Name (for example: Church YouTube)"; setSingleLine() }
        val server = EditText(this).apply { hint = "Server address (rtmp://…)"; setSingleLine() }
        val key = EditText(this).apply { hint = "Stream key"; setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val paste = TextView(this).apply { text = "PASTE KEY FROM CLIPBOARD"; textSize = 13f; setPadding(0, dp(10), 0, dp(4)); setTextColor(ContextCompat.getColor(context, R.color.blue)); setTypeface(typeface, android.graphics.Typeface.BOLD) }
        paste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val t = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) key.setText(t) else toast("Clipboard is empty")
        }
        val getKey = TextView(this).apply { textSize = 13f; setPadding(0, dp(6), 0, dp(10)); setTextColor(ContextCompat.getColor(context, R.color.blue)); setTypeface(typeface, android.graphics.Typeface.BOLD) }
        getKey.setOnClickListener {
            val l = Destinations.keyLinks(Destinations.PLATFORMS[plat.selectedItemPosition]).firstOrNull()
            if (l != null) openInBrowser(l.second)
        }
        lay.addView(plat); lay.addView(name); lay.addView(server); lay.addView(key); lay.addView(paste); lay.addView(getKey)
        var lastPreset = ""
        plat.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val p0 = Destinations.PLATFORMS[pos]
                if (server.text.isBlank() || server.text.toString() == lastPreset) server.setText(Destinations.preset(p0))
                lastPreset = Destinations.preset(p0)
                val kl = Destinations.keyLinks(p0).firstOrNull()
                getKey.text = if (kl != null) "${kl.first}  (opens the page where you copy the stream key)" else ""
                getKey.visibility = if (kl != null) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        if (old != null) {
            name.setText(old.name); server.setText(old.server); key.setText(old.key)
            plat.setSelection(Destinations.PLATFORMS.indexOf(old.platform).coerceAtLeast(0))
        } else if (startPlatform != null) plat.setSelection(Destinations.PLATFORMS.indexOf(startPlatform).coerceAtLeast(0))
        val b = AlertDialog.Builder(this).setTitle(if (old == null) "Add destination" else "Edit destination").setView(lay)
            .setPositiveButton("Save") { _, _ ->
                val pf = Destinations.PLATFORMS[plat.selectedItemPosition]
                var srv = server.text.toString().trim(); var k = key.text.toString().trim()
                if (k.isEmpty() && Regex("^rtmps?://[^/]+/[^/]+/.+").containsMatchIn(srv)) {       // whole address pasted into the server box
                    k = srv.substringAfterLast('/'); srv = srv.substringBeforeLast('/')
                }
                val d = Destinations0(old?.id ?: java.util.UUID.randomUUID().toString().take(8), pf, name.text.toString().trim(), srv, k, old?.enabled ?: true, old?.ref ?: "")
                dests = if (old == null) dests + d else dests.map { if (it.id == old.id) d else it }
                Destinations.save(prefs, dests); renderDests(); applyDestsLive()
            }.setNegativeButton("Cancel", null)
        if (old != null) b.setNeutralButton("Delete") { _, _ -> dests = dests.filter { it.id != old.id }; Destinations.save(prefs, dests); renderDests(); applyDestsLive() }
        b.show()
    }

    /** Opens the platform's live-stream page in the phone's browser (not its app) with plain steps. */
    private fun guideToKey(platform: String) {
        val links = Destinations.keyLinks(platform)
        val b = AlertDialog.Builder(this).setTitle("Get your $platform stream key").setMessage(Destinations.steps(platform))
            .setNegativeButton("Cancel", null)
        links.getOrNull(0)?.let { l -> b.setPositiveButton(l.first) { _, _ -> openInBrowser(l.second) } }
        links.getOrNull(1)?.let { l -> b.setNeutralButton(l.first) { _, _ -> openInBrowser(l.second) } }
        b.show()
    }

    private fun openInBrowser(url: String) {
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            i.selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)   // the browser, so the platform's own app does not take over
            startActivity(i)
        } catch (_: Exception) {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) { toast("Could not open the browser") }
        }
    }

    private fun pickSchedule() {
        val now = java.util.Calendar.getInstance()
        android.app.DatePickerDialog(this, { _, y, m, d ->
            android.app.TimePickerDialog(this, { _, hh, mm ->
                val c = java.util.Calendar.getInstance().apply { set(y, m, d, hh, mm, 0); set(java.util.Calendar.MILLISECOND, 0) }
                if (c.timeInMillis <= System.currentTimeMillis()) { toast("Pick a time in the future"); return@TimePickerDialog }
                prefs.edit().putLong("schedAt", c.timeInMillis).apply()
                toast("Scheduled. Keep this app open and the phone on charge.")
            }, now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE), true).show()
        }, now.get(java.util.Calendar.YEAR), now.get(java.util.Calendar.MONTH), now.get(java.util.Calendar.DAY_OF_MONTH)).show()
    }

    /** Called every 0.5 s: countdown text, auto-start at the scheduled time, and per-destination status. */
    private fun tickLive() {
        val at = prefs.getLong("schedAt", 0L)
        val t = v<TextView>(R.id.schedText)
        if (at > 0) {
            val left = (at - System.currentTimeMillis()) / 1000
            if (left <= 0) {
                prefs.edit().remove("schedAt").apply()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (!StreamEngine.streaming) { toast("Scheduled time reached - going live"); startStreaming() }
            } else {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                t.text = "Goes live " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at)) + "  (in " + fmtTime(left) + ")"
            }
        } else if (conn == Conn.LIVE) {
            t.text = "Not scheduled. Set a time and Groove CamLink starts the broadcast by itself (keep the app open and the phone charging)."
        }
        if (conn == Conn.LIVE) { Nets.start(applicationContext); v<TextView>(R.id.netStatus).text = Nets.summary() }
        if (conn == Conn.LIVE && StreamEngine.streaming) {
            for ((id, s) in StreamEngine.rtmpStatuses()) destStatusViews[id]?.text = s
        }
    }

    private fun setupObsCard() {
        fun pick(c: Conn) {
            if (StreamEngine.running) { toast("Stop streaming first, then switch"); return }
            setConn(c); refreshObsCard()
        }
        v<View>(R.id.obsTcp).setOnClickListener { pick(Conn.WIFI) }
        v<View>(R.id.obsSrt).setOnClickListener { pick(Conn.SRT_LISTEN) }
        v<View>(R.id.obsLive).setOnClickListener { pick(Conn.LIVE) }
        setupLiveCard()
        setupStudioPanel()
        setupMixer()
        v<View>(R.id.obsCopy).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("OBS address", obsUrlShown))
            toast("Address copied - paste it in OBS")
        }
    }

    private var progSelect = false
    private var filledCam = -1
    private var encCache: List<MediaCodecInfo>? = null

    private fun encodes(w: Int, h: Int): Boolean {
        var list = encCache
        if (list == null) {
            list = try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { ci ->
                    ci.isEncoder && ci.supportedTypes.any { it.equals("video/hevc", true) || it.equals("video/avc", true) }
                }
            } catch (_: Exception) { emptyList() }
            encCache = list
        }
        if (list.isEmpty()) return true
        return list.any { ci ->
            ci.supportedTypes.filter { it.equals("video/hevc", true) || it.equals("video/avc", true) }.any { t ->
                try {
                    val vc = ci.getCapabilitiesForType(t).videoCapabilities
                    vc.isSizeSupported(w, h) || vc.isSizeSupported(h, w)
                } catch (_: Exception) { true }
            }
        }
    }

    /** Fill the resolution list for the selected camera. 1080p is always first (= default). Only rebuilt when the camera changes. */
    private fun fillResolutions(force: Boolean = false) {
        val ci = v<Spinner>(R.id.camera).selectedItemPosition
        val c = cams.getOrNull(ci) ?: return
        if (!force && ci == filledCam && v<Spinner>(R.id.resolution).adapter != null) return
        filledCam = ci
        val order = listOf(1920 to 1080, 1280 to 720, 2560 to 1440, 3840 to 2160)
        var sizes = order.filter { it in c.sizes }
        if (sizes.isEmpty()) sizes = c.sizes
        shownSizes = sizes
        v<Spinner>(R.id.resolution).adapter = spinnerAdapter(sizes.map { (w, h) ->
            when (w) { 3840 -> "4K  ${w}x$h"; 1920 -> "1080p  ${w}x$h  (default)"; 1280 -> "720p  ${w}x$h"; else -> "${w}x$h" } })
        v<Spinner>(R.id.resolution).setSelection(0)
    }

    private var shownSizes: List<Pair<Int, Int>> = emptyList()
    private fun selectedSize(): Pair<Int, Int> =
        shownSizes.getOrNull(v<Spinner>(R.id.resolution).selectedItemPosition) ?: (1920 to 1080)

    private fun setupPreviews() {
        val card = v<View>(R.id.previewCard)
        card.clipToOutline = true
        card.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, o: Outline) { o.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat()) }
        }
        setupObsCard()
        setupProd()
        setupPro()
        setupProfiles()
        maybeWelcome()
        bindTexture(v(R.id.preview), "home", GlRotator.Fit.COVER)
        bindTexture(v(R.id.fsPreview), "fs", GlRotator.Fit.COVER)
        bindTexture(v(R.id.mixPrev), "mixpv", GlRotator.Fit.COVER)
    }

    private fun bindTexture(tv: TextureView, key: String, fit: GlRotator.Fit) {
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                val s = Surface(st)
                previewSurfaces[key] = s
                Thread { StreamEngine.addPreview(key, s, fit) }.start()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                // Detach from the GPU first (blocks briefly), then let the system free the texture.
                StreamEngine.removePreview(key)
                previewSurfaces.remove(key)?.release()
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun startPreviewIfPossible() {
        if (!hasPerms() || cams.isEmpty()) return
        val c = try { buildConfig() } catch (_: Exception) { return }
        Thread { StreamEngine.startPreview(applicationContext, c) }.start()
    }

    // ------------------------------------------------------------------ Home

    private fun setupHome() {
        v<View>(R.id.btnSettings).setOnClickListener { showPage(Page.SETTINGS) }
        v<View>(R.id.badge).setOnClickListener { showPage(Page.SETTINGS) }
        v<View>(R.id.btnFullscreen).setOnClickListener { setFullscreen(true) }
        attachPinch(v<View>(R.id.previewCard)); attachPinch(v<View>(R.id.fsOverlay))
        v<View>(R.id.zoom1).setOnClickListener { StreamEngine.zoomTo(1f) }
        v<View>(R.id.zoom2).setOnClickListener { StreamEngine.zoomTo(2f) }
        v<View>(R.id.zoom3).setOnClickListener { StreamEngine.zoomTo(5f) }
        val doRotate = View.OnClickListener {
            StreamEngine.rotateQuarter()
            prefs.edit().putInt("autoOff2", StreamEngine.autoOffset).apply()
            v<Spinner>(R.id.orient).setSelection(StreamEngine.orientMode.coerceIn(0, 4))
            toast("Picture rotated")
        }
        v<View>(R.id.btnRotate).setOnClickListener(doRotate)
        v<View>(R.id.btnFsRotate).setOnClickListener(doRotate)
        // Tapping the status pill when it says Error clears the message and restarts the preview.
        v<View>(R.id.readyPill).setOnClickListener {
            if (StreamEngine.error != null && !StreamEngine.streaming && !StreamEngine.recording) {
                StreamEngine.clearError()
                startPreviewIfPossible()
            }
        }
        v<View>(R.id.btnFsClose).setOnClickListener { setFullscreen(false) }

        v<View>(R.id.btnStream).setOnClickListener {
            if (StreamEngine.streaming) AlertDialog.Builder(this).setTitle("End the broadcast?")
                .setMessage("Streaming will stop on every destination. This cannot be undone while you are live.")
                .setPositiveButton("END BROADCAST") { _, _ -> stopStreaming() }.setNegativeButton("KEEP LIVE", null).show()
            else startStreaming()
        }
        v<View>(R.id.btnRecord).setOnClickListener { if (StreamEngine.recording) stopRecording() else startRecording() }
        v<View>(R.id.recInfo).setOnClickListener {
            AlertDialog.Builder(this).setTitle("Local recording")
                .setMessage("RECORD saves an MP4 video with sound on this phone (Movies/GrooveCamLink). It works with or without " +
                    "streaming, and you can stop it without interrupting the stream. Find your videos under Recordings.")
                .setPositiveButton("OK", null).show()
        }

        v<View>(R.id.tileWifi).setOnClickListener { setConn(Conn.WIFI) }
        v<View>(R.id.tileUsb).setOnClickListener { setConn(Conn.USB) }
        v<View>(R.id.tileMore).setOnClickListener { chooseAdvanced() }
        v<View>(R.id.methodPill).setOnClickListener { chooseAny(it) }

        collapsible(R.id.netHead, R.id.netBody, R.id.netChevron, true)
        collapsible(R.id.idHead, R.id.idBody, R.id.idChevron, false)
        collapsible(R.id.hubHead, R.id.hubBody, R.id.hubChevron, false)

        v<View>(R.id.btnScanQr).setOnClickListener {
            if (!hasPerms()) { requestPerms(); return@setOnClickListener }
            // The scanner needs the camera: let go of the preview camera first so the two don't fight over it.
            Thread {
                StreamEngine.releaseCameraForOtherScreen()
                runOnUiThread {
                    scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false)
                        .setOrientationLocked(false).setPrompt("Point at the QR on the Groove Hub /pair page"))
                }
            }.start()
        }
        v<View>(R.id.recordingsCard).setOnClickListener { showPage(Page.RECS) }
        v<View>(R.id.btnViewAll).setOnClickListener { showPage(Page.RECS) }
    }

    private fun collapsible(head: Int, body: Int, chevron: Int, openAtStart: Boolean) {
        val b = v<View>(body)
        val c = v<View>(chevron)
        b.visibility = if (openAtStart) View.VISIBLE else View.GONE
        c.rotation = if (openAtStart) 180f else 0f
        v<View>(head).setOnClickListener {
            val open = b.visibility != View.VISIBLE
            b.visibility = if (open) View.VISIBLE else View.GONE
            ObjectAnimator.ofFloat(c, View.ROTATION, if (open) 180f else 0f).setDuration(180).start()
        }
    }

    private fun setConn(c: Conn) {
        conn = c
        refreshConn()
        prefs.edit().putInt("conn", c.ordinal).apply()
        startControl()
    }

    private fun chooseAdvanced() {
        val opts = listOf(Conn.SRT_LISTEN, Conn.SRT_CALL, Conn.BONDED)
        val labels = opts.map { Mode.values()[it.mode.ordinal].label }.toTypedArray()
        AlertDialog.Builder(this).setTitle("More connection methods")
            .setItems(labels) { _, i -> setConn(opts[i]) }.show()
    }

    private fun chooseAny(anchor: View) {
        val pm = PopupMenu(this, anchor)
        Conn.values().forEachIndexed { i, c -> pm.menu.add(0, i, i, c.tile) }
        pm.setOnMenuItemClickListener { setConn(Conn.values()[it.itemId]); true }
        pm.show()
    }

    private fun refreshConn() {
        fun tile(id: Int, selected: Boolean, label: String? = null) {
            val t = v<View>(id)
            t.setBackgroundResource(if (selected) R.drawable.bg_tile_sel else R.drawable.bg_tile)
            v<View>(if (id == R.id.tileWifi) R.id.tileWifiCheck else if (id == R.id.tileUsb) R.id.tileUsbCheck else R.id.tileMoreCheck)
                .visibility = if (selected) View.VISIBLE else View.GONE
            val iconId = when (id) { R.id.tileWifi -> R.id.tileWifiIcon; R.id.tileUsb -> R.id.tileUsbIcon; else -> R.id.tileMoreIcon }
            v<ImageView>(iconId).setColorFilter(if (selected) ContextCompat.getColor(this, R.color.blue) else ContextCompat.getColor(this, R.color.icon_grey))
            if (label != null) {
                val lid = when (id) { R.id.tileWifi -> R.id.tileWifiLabel; R.id.tileUsb -> R.id.tileUsbLabel; else -> R.id.tileMoreLabel }
                v<TextView>(lid).text = label
            }
        }
        val advanced = conn == Conn.SRT_LISTEN || conn == Conn.SRT_CALL || conn == Conn.BONDED
        tile(R.id.tileWifi, conn == Conn.WIFI)
        tile(R.id.tileUsb, conn == Conn.USB)
        tile(R.id.tileMore, advanced, if (advanced) conn.tile else "More")
        v<TextView>(R.id.methodPillText).text = conn.tile
        val port = text(R.id.port).ifEmpty { "5000" }
        val hint = when (conn) {
            Conn.WIFI -> ""
            Conn.USB -> "USB: plug the phone into the PC and turn on USB debugging. The Groove Hub reaches the phone through the cable " +
                "(port $port) — no Wi-Fi needed."
            Conn.SRT_LISTEN -> "The PC / OBS connects to this phone: srt://<phone address>:$port (see About for the phone address)."
            Conn.SRT_CALL -> "The phone pushes to the PC. Enter the PC address above and start an SRT listener on port $port in OBS / vMix / the Hub."
            Conn.BONDED -> "Wi-Fi and mobile data are combined for a steadier link. Enter the address of the PC running the Groove Hub receiver."
            Conn.LIVE -> "Broadcast: the phone sends straight to Facebook, YouTube, Instagram, TikTok or your own RTMP server (set them on Home)."
        }
        val h = v<TextView>(R.id.connHint)
        h.text = hint
        h.visibility = if (hint.isEmpty()) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ start / stop

    private fun buildConfig(): StreamConfig {
        val cam = cams.getOrNull(v<Spinner>(R.id.camera).selectedItemPosition) ?: throw IllegalStateException("No camera found")
        val (w, h) = selectedSize().takeIf { it in cam.sizes } ?: (cam.sizes.firstOrNull { it.first == 1920 } ?: cam.sizes.first())
        val m = conn.mode
        val defLatency = if (m == Mode.SRT_BONDED) 1200 else 200
        val sid = text(R.id.streamId).ifEmpty { "cam1" }
        return StreamConfig(
            mode = m, cameraId = cam.id, width = w, height = h,
            fps = fpsOptions[v<Spinner>(R.id.fps).selectedItemPosition.coerceIn(0, fpsOptions.size - 1)],
            hevc = v<Spinner>(R.id.codec).selectedItemPosition == 0 && m != Mode.RTMP,
            bitrateKbps = ((text(R.id.bitrate).toDoubleOrNull() ?: defaultMbps(w, h)) * 1000).toInt(),
            audio = v<Switch>(R.id.audioOn).isChecked,
            rtmpTargets = Destinations.targets(dests),
            vertical = vertical,
            backup = v<Switch>(R.id.backupRec).isChecked,
            audioDeviceId = micDevices.getOrNull(v<Spinner>(R.id.micSource).selectedItemPosition)?.id ?: 0,
            audioKbps = audioRates[v<Spinner>(R.id.audioBitrate).selectedItemPosition.coerceIn(0, audioRates.size - 1)],
            host = text(R.id.host),
            port = text(R.id.port).toIntOrNull() ?: 5000,
            srtLatencyMs = text(R.id.latency).toIntOrNull() ?: defLatency,
            passphrase = text(R.id.passphrase),
            streamId = sid,
            adaptive = v<Switch>(R.id.adaptive).isChecked,
            name = text(R.id.camName).ifEmpty { sid },
            hubHost = text(R.id.hubHost),
            hubPort = ctlPort,
            hubPin = text(R.id.hubPin),
        )
    }

    /** 2.5 Mbps by default: works on weak mobile networks. Raise it in Settings for a strong connection. */
    private fun defaultMbps(w: Int, h: Int) = 2.5

    private fun prepare(forStream: Boolean): StreamConfig? {
        if (!hasPerms()) { requestPerms(); return null }
        val c = try { buildConfig() } catch (e: Exception) { toast(e.message ?: "Check the settings"); return null }
        if (forStream && c.mode == Mode.RTMP) {
            if (c.rtmpTargets.isEmpty()) { toast("Switch on at least one broadcast destination first"); return null }
            if (c.rtmpTargets.any { !it.url.contains("://") || it.url.substringAfter("://").count { ch -> ch == '/' } < 2 }) {
                toast("A destination is missing its stream key"); return null
            }
        } else if (forStream) {
            if (c.port !in 1..65535) { toast("Server port must be between 1 and 65535"); return null }
            if ((c.mode == Mode.SRT_CALLER || c.mode == Mode.SRT_BONDED) && c.host.isEmpty()) {
                toast("Enter the PC / Server Address first"); return null
            }
        }
        savePrefs()
        return c
    }

    private fun startStreaming() {
        val c = prepare(true) ?: return
        StreamEngine.cfg = c
        ContextCompat.startForegroundService(this, Intent(this, StreamService::class.java).setAction(StreamService.ACTION_START))
    }

    private fun stopStreaming() {
        startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP))
    }

    private fun startRecording() {
        val c = prepare(false) ?: return
        StreamEngine.cfg = if (StreamEngine.streaming) StreamEngine.cfg else c
        // The recording uses the settings the camera is already running with when a stream is live.
        ContextCompat.startForegroundService(this, Intent(this, StreamService::class.java).setAction(StreamService.ACTION_REC_START))
    }

    private fun stopRecording() {
        startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_REC_STOP))
    }

    // ------------------------------------------------------------------ live status

    private fun fmtTime(sec: Long) = "%d:%02d:%02d".format(sec / 3600, (sec / 60) % 60, sec % 60)

    private fun refreshLive() {
        val streaming = StreamEngine.streaming
        val recording = StreamEngine.recording
        val err = StreamEngine.error

        if (!stateSynced) { stateSynced = true; wasStreaming = streaming; wasRecording = recording }
        if (streaming && !wasStreaming) { wasStreaming = true; onStreamStarted() }
        else if (!streaming && wasStreaming) {
            wasStreaming = false; hideLiveBanner()
            if (StreamEngine.fileEnded) {
                StreamEngine.fileEnded = false
                if (glLive()) {
                    if (dests.any { it.enabled && it.ref.isNotEmpty() }) { toast("Video finished - ending the broadcast..."); goLiveTap() }
                    else prefs.edit().putBoolean("glLive", false).apply()
                }
            }
        }
        if (recording && !wasRecording) { wasRecording = true; toast("Recording started") }
        else if (!recording && wasRecording) { wasRecording = false; toast("Recording stopped and saved") }
        refreshGoLive()
        // buttons
        v<View>(R.id.btnStream).setBackgroundResource(if (streaming) R.drawable.bg_btn_stop else R.drawable.bg_btn_start)
        v<ImageView>(R.id.btnStreamIcon).setImageResource(if (streaming) R.drawable.ic_stop else R.drawable.ic_play)
        v<TextView>(R.id.btnStreamText).text = if (streaming) "STOP STREAMING" else "START STREAMING"
        v<ImageView>(R.id.btnRecordIcon).setImageResource(if (recording) R.drawable.ic_stop else R.drawable.ic_dot)
        v<TextView>(R.id.btnRecordText).apply {
            text = if (recording) "STOP RECORDING" else "RECORD"
        }

        // status row
        v<TextView>(R.id.streamState).text = if (!streaming && err != null && !recording) "Error" else StreamEngine.streamStateText()
        v<TextView>(R.id.timer).text = fmtTime(StreamEngine.streamSeconds())
        v<ImageView>(R.id.signalIcon).setColorFilter(ContextCompat.getColor(this, if (streaming) R.color.green_top else R.color.text_muted))

        // pill
        val pill = v<View>(R.id.readyPill)
        val pt = v<TextView>(R.id.readyText)
        val dot = v<ImageView>(R.id.readyDot)
        val (label, live) = when {
            streaming && recording -> "Live + REC" to true
            streaming -> "Live" to true
            recording -> "Recording" to true
            err != null -> "Error" to true
            else -> "Ready" to false
        }
        pt.text = label
        pill.setBackgroundResource(if (live) R.drawable.bg_pill_live else R.drawable.bg_pill_ready)
        val pc = ContextCompat.getColor(this, if (live) R.color.red_top else R.color.ready_text)
        pt.setTextColor(pc); dot.setColorFilter(pc)

        // recording panel
        val panel = v<View>(R.id.recPanel)
        panel.setBackgroundResource(if (recording) R.drawable.bg_rec_panel_live else R.drawable.bg_rec_panel)
        v<TextView>(R.id.recTitle).text = if (recording) "Recording" else "Not Recording"
        val saved = StreamEngine.lastSaved
        v<TextView>(R.id.recSub).text = when {
            recording -> "${fmtTime(StreamEngine.recordSeconds())} · ${"%.1f".format(StreamEngine.recordingBytes() / 1048576.0)} MB"
            StreamEngine.notice != null -> "⚠ " + StreamEngine.notice
            saved != null -> "Saved: $saved"
            else -> "Tap Record to start local recording"
        }
        if (saved != null && saved != lastSavedShown && !recording) { lastSavedShown = saved; refreshRecordingsCount(); if (page == Page.RECS) loadRecordings() }

        StreamEngine.cappedTo?.let { cs ->
            StreamEngine.cappedTo = null
            val i = shownSizes.indexOf(cs)
            if (i >= 0 && i != v<Spinner>(R.id.resolution).selectedItemPosition) { progSelect = true; v<Spinner>(R.id.resolution).setSelection(i) }
            StreamEngine.notice?.let { toast(it) }
        }

        // badge
        val c = try { buildConfig() } catch (_: Exception) { null }
        if (c != null) {
            val q = if (c.width >= 3840) "4K" else "${c.height}p"
            v<TextView>(R.id.badgeText).text = "$q • ${c.fps}fps"
        }

        // preview hint (also shows errors)
        val hint = v<TextView>(R.id.previewHint)
        val camOn = StreamEngine.controller() != null
        when {
            !hasPerms() -> { hint.visibility = View.VISIBLE; hint.text = "Allow camera and microphone access to see the preview" }
            err != null -> { hint.visibility = View.VISIBLE; hint.text = "⚠ $err" }
            camOn -> hint.visibility = View.GONE
            else -> { hint.visibility = View.VISIBLE; hint.text = "Starting camera…" }
        }
        if (err != null && err != lastErrorShown) { lastErrorShown = err; toast(err) }
        if (err == null) lastErrorShown = null

        // tally
        updateTally()

        // hub status
        val cs = Control.statusText()
        val okColor = ContextCompat.getColor(this, R.color.ready_text)
        val greyColor = ContextCompat.getColor(this, R.color.text_secondary)
        val hs = v<TextView>(R.id.hubStatus)
        val sub = v<TextView>(R.id.hubSub)
        if (Control.connected) {
            val t = "✔ Paired and connected to the Hub" + if (Control.clockSynced) " · clock synced" else ""
            hs.text = t; hs.setTextColor(okColor)
            sub.text = "✔ Connected to Groove Hub"; sub.setTextColor(okColor)
            if (!hubWasConnected) { hubWasConnected = true; if (pairingPending) { pairingPending = false; toast("✔ Connected to the Hub") } }
        } else {
            hubWasConnected = false
            hs.text = when {
                pairingPending -> "Paired — connecting to the Hub…" + if (cs.isNotEmpty()) "\n$cs" else ""
                cs.isNotEmpty() -> cs
                else -> "Not paired"
            }
            hs.setTextColor(greyColor)
            sub.text = "Pair with Groove Hub for remote control."; sub.setTextColor(greyColor)
        }

        if (fullscreen) {
            v<TextView>(R.id.fsInfo).text = (if (streaming) "● LIVE ${fmtTime(StreamEngine.streamSeconds())}   " else "") +
                (if (recording) "● REC ${fmtTime(StreamEngine.recordSeconds())}" else "")
            v<View>(R.id.fsInfo).visibility = if (streaming || recording) View.VISIBLE else View.GONE
        }

        if (page == Page.AUDIO || page == Page.HOME) refreshAudioLive() else if (meter.active) meter.stop()
        if (page == Page.HOME && (Uploader.busy || Uploader.status.isNotEmpty())) v<TextView>(R.id.uploadStatus).text = (if (Uploader.busy) "Uploading: " else "Last upload: ") + Uploader.status
    }

    private fun updateTally() {
        val root = v<View>(R.id.root)
        val label = v<TextView>(R.id.onAir)
        when (Control.tally) {
            "program" -> { root.setBackgroundColor(Color.parseColor("#8B0000")); label.visibility = View.VISIBLE; label.text = "● ON AIR" }
            "preview" -> { root.setBackgroundColor(Color.parseColor("#006400")); label.visibility = View.VISIBLE; label.text = "NEXT (preview)" }
            else -> { root.setBackgroundColor(ContextCompat.getColor(this, R.color.bg)); label.visibility = View.GONE }
        }
    }

    // ------------------------------------------------------------------ pages / navigation

    private fun setupNav() {
        v<View>(R.id.navHome).setOnClickListener { showPage(Page.HOME) }
        v<View>(R.id.navRecs).setOnClickListener { showPage(Page.RECS) }
        v<View>(R.id.navAudio).setOnClickListener { showPage(Page.AUDIO) }
        v<View>(R.id.navAbout).setOnClickListener { moreMenu() }
        v<View>(R.id.settingsBack).setOnClickListener { showPage(Page.HOME) }
    }

    private fun showPage(p: Page) {
        page = p
        backCallback.isEnabled = fullscreen || p != Page.HOME
        v<View>(R.id.pageHome).visibility = if (p == Page.HOME) View.VISIBLE else View.GONE
        v<View>(R.id.pageSettings).visibility = if (p == Page.SETTINGS) View.VISIBLE else View.GONE
        v<View>(R.id.pageRecs).visibility = if (p == Page.RECS) View.VISIBLE else View.GONE
        v<View>(R.id.pageAudio).visibility = if (p == Page.AUDIO) View.VISIBLE else View.GONE
        v<View>(R.id.pageAbout).visibility = if (p == Page.ABOUT) View.VISIBLE else View.GONE

        val sel = when (p) { Page.HOME, Page.SETTINGS -> 0; Page.RECS -> 1; Page.AUDIO -> 2; Page.ABOUT -> 3 }
        val items = listOf(
            Triple(R.id.navHome, R.id.navHomeIcon, R.id.navHomeLabel), Triple(R.id.navRecs, R.id.navRecsIcon, R.id.navRecsLabel),
            Triple(R.id.navAudio, R.id.navAudioIcon, R.id.navAudioLabel), Triple(R.id.navAbout, R.id.navAboutIcon, R.id.navAboutLabel))
        items.forEachIndexed { i, (_, icon, label) ->
            val col = ContextCompat.getColor(this, if (i == sel) R.color.blue else R.color.text_secondary)
            v<ImageView>(icon).setColorFilter(col)
            v<TextView>(label).setTextColor(col)
        }
        val nav = v<View>(R.id.nav)
        val ind = v<View>(R.id.navIndicator)
        nav.post {
            val itemW = nav.width / 4f
            val x = itemW * sel + (itemW - ind.width) / 2f
            ObjectAnimator.ofFloat(ind, View.TRANSLATION_X, x).setDuration(200).start()
        }
        when (p) {
            Page.RECS -> loadRecordings()
            Page.AUDIO -> refreshAudioInfo()
            Page.ABOUT -> fillAbout()
            else -> {}
        }
    }

    // ------------------------------------------------------------------ full screen preview

    private fun setFullscreen(on: Boolean) {
        fullscreen = on
        backCallback.isEnabled = on || page != Page.HOME
        v<View>(R.id.fsOverlay).visibility = if (on) View.VISIBLE else View.GONE
        requestedOrientation = if (on) (if (vertical) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val ctl = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctl.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            ctl.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // ------------------------------------------------------------------ Settings

    private fun setupSettings() {
        val camSpin = v<Spinner>(R.id.camera)
        val onChange = object : AdapterView.OnItemSelectedListener {
            var first = true
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (p === camSpin) { fillResolutions(); showFileRow() }
                if (first) { first = false; return }
                refreshPreviewConfig()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        camSpin.onItemSelectedListener = onChange
        setupFileRow()
        listOf(R.id.resolution, R.id.fps).forEach { id ->
            v<Spinner>(id).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                var first = true
                override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, i: Long) {
                    if (first) { first = false; return }
                    if (progSelect) progSelect = false else if (id == R.id.resolution) StreamEngine.resetCaps()
                    refreshPreviewConfig()
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        v<Spinner>(R.id.orient).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) { StreamEngine.orientMode = pos }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        val zoom = v<SeekBar>(R.id.zoom)
        val zoomLabel = v<TextView>(R.id.zoomLabel)
        zoom.setOnSeekBarChangeListener(simpleSeek { p ->
            val c = cams.getOrNull(v<Spinner>(R.id.camera).selectedItemPosition) ?: return@simpleSeek
            val z = c.zoomMin + (c.zoomMax - c.zoomMin) * (p / 100f) * (p / 100f)   // finer control at low zoom
            zoomLabel.text = "Zoom ${"%.1f".format(z)}x"
            StreamEngine.zoomTo(z)
        })
        val ev = v<SeekBar>(R.id.ev)
        val evLabel = v<TextView>(R.id.evLabel)
        ev.setOnSeekBarChangeListener(simpleSeek { p ->
            val cam = StreamEngine.controller() ?: return@simpleSeek
            val (lo, hi) = cam.evRange()
            val value = lo + ((hi - lo) * p / 100f).toInt()
            evLabel.text = "Exposure ${"%.1f".format(value * cam.evStep())} EV"
            cam.ev = value; cam.applySettings()
        })
        v<Switch>(R.id.torch).setOnCheckedChangeListener { _, on ->
            StreamEngine.torchWanted = on; StreamEngine.controller()?.let { it.torch = on; it.applySettings() }
        }
        v<Switch>(R.id.lock).setOnCheckedChangeListener { _, on ->
            StreamEngine.controller()?.let { it.lockExposureFocus = on; it.applySettings() }
        }
    }

    private fun refreshPreviewConfig() {
        startPreviewIfPossible()          // idle: reopen the camera; live: only a lens change is applied (hot swap)
    }

    private fun simpleSeek(f: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) f(p) }
        override fun onStartTrackingTouch(s: SeekBar?) {}
        override fun onStopTrackingTouch(s: SeekBar?) {}
    }

    // ------------------------------------------------------------------ Audio

    private var micDevices: List<android.media.AudioDeviceInfo?> = listOf(null)

    private fun micLabel(d: android.media.AudioDeviceInfo): String {
        val kind = when (d.type) {
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> "USB mic"
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headset / mic"
            android.media.AudioDeviceInfo.TYPE_LINE_ANALOG, android.media.AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line in"
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth mic"
            else -> "External mic"
        }
        val n = d.productName?.toString().orEmpty()
        return if (n.isNotBlank()) "$kind: $n" else kind
    }

    private var monDevs: List<android.media.AudioDeviceInfo?> = listOf(null)
    private fun refreshMonitorDevs() {
        val sp = v<Spinner>(R.id.monitorDev)
        val all = Monitor.allHeadphones(this)
        val sig = all.joinToString("|") { Monitor.label(it) }
        if (sig == monSig && sp.adapter != null) return
        monSig = sig
        monDevs = listOf<android.media.AudioDeviceInfo?>(null) + all
        sp.onItemSelectedListener = null
        sp.adapter = spinnerAdapter(listOf("Automatic (jack, Bluetooth, then USB)") + all.map { Monitor.label(it) })
        val keep = prefs.getString("monitorDev", "").orEmpty()
        val idx = all.indexOfFirst { Monitor.label(it) == keep }
        sp.setSelection(if (idx >= 0) idx + 1 else 0, false)
        Monitor.preferred = if (idx >= 0) keep else ""
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val d = monDevs.getOrNull(pos)
                val key = d?.let { Monitor.label(it) } ?: ""
                prefs.edit().putString("monitorDev", key).apply()
                Monitor.preferred = key
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun refreshMics() {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val ext = am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).filter {
            it.type in listOf(android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_LINE_ANALOG,
                android.media.AudioDeviceInfo.TYPE_LINE_DIGITAL, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY, 26 /* BLE headset */)
        }
        val sp = v<Spinner>(R.id.micSource)
        val sig = ext.joinToString("|") { micLabel(it) }
        if (sig == micSig && sp.adapter != null) return                      // nothing changed: leave the list (and an open dropdown) alone
        micSig = sig
        val keepKey = prefs.getString("micPref", "")                         // the saved choice, never overwritten by a refresh
        micDevices = listOf<android.media.AudioDeviceInfo?>(null) + ext
        sp.onItemSelectedListener = null
        sp.adapter = spinnerAdapter(listOf("Phone microphone (built-in)") + ext.map { micLabel(it) })
        val idx = ext.indexOfFirst { micLabel(it) == keepKey }
        sp.setSelection(if (idx >= 0) idx + 1 else 0, false)
        attachMicListener(sp)
        val usb = ext.count { it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE || it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET }
        if (usb >= 1) v<TextView>(R.id.micNote).text = "Android lets only ONE USB audio device be active at a time (the one plugged in last wins). For two mics at once, use one USB plus one 3.5 mm or Bluetooth mic."
    }

    private var micSig = ""
    private var monSig = ""
    private fun setupMics() {
        refreshMics()
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        refreshMonitorDevs()
        am.registerAudioDeviceCallback(object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(a: Array<out android.media.AudioDeviceInfo>?) { try { refreshMics(); refreshMonitorDevs() } catch (_: Throwable) { } }
            override fun onAudioDevicesRemoved(a: Array<out android.media.AudioDeviceInfo>?) { try { refreshMics(); refreshMonitorDevs() } catch (_: Throwable) { } }
        }, ui)
    }

    private fun attachMicListener(sp: Spinner) {
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val d = micDevices.getOrNull(pos)
                prefs.edit().putString("micPref", d?.let { micLabel(it) } ?: "").apply()
                if (d != null && d.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO && Build.VERSION.SDK_INT >= 31 &&
                    ContextCompat.checkSelfPermission(this@MainActivity, "android.permission.BLUETOOTH_CONNECT") != PackageManager.PERMISSION_GRANTED)
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf("android.permission.BLUETOOTH_CONNECT"), 2)
                v<TextView>(R.id.micNote).text = if (d == null) "Using the phone's own microphone. Applies the next time you start."
                    else "Using ${micLabel(d)}. Applies the next time you start. (USB or wired mics sound best; Bluetooth mics are lower quality.)"
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun showRecStore() {
        val tree = Mp4Recorder.treeUri(this)
        v<TextView>(R.id.recStoreValue).text = if (tree == null) "Phone storage (Movies/GrooveCamLink)" else {
            val id = try { android.provider.DocumentsContract.getTreeDocumentId(tree) } catch (_: Exception) { "" }
            val ok = Mp4Recorder.treeReady(this, tree)
            "SD card / USB: " + id.replace(":", " / ").ifBlank { "chosen folder" } + if (ok) "" else "  (not connected, saving to phone)"
        }
    }

    private val shutterSound by lazy { android.media.MediaActionSound().also { it.load(android.media.MediaActionSound.SHUTTER_CLICK) } }
    private fun snapPhoto() {
        if (StreamEngine.controller() == null) { toast("Start the camera first"); return }
        // Instant feedback: click sound, white flash and a buzz the moment the button is touched; the saving happens in the background.
        try { shutterSound.play(android.media.MediaActionSound.SHUTTER_CLICK) } catch (_: Throwable) {}
        try {
            val dv = window.decorView
            dv.foreground = android.graphics.drawable.ColorDrawable(0xFFFFFFFF.toInt())
            dv.foreground.alpha = 200
            android.animation.ValueAnimator.ofInt(200, 0).apply { duration = 220; addUpdateListener { dv.foreground?.alpha = it.animatedValue as Int }; addListener(object : android.animation.AnimatorListenerAdapter() { override fun onAnimationEnd(a: android.animation.Animator) { dv.foreground = null } }) }.start()
        } catch (_: Throwable) {}
        v<View>(R.id.btnPhoto).performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        StreamEngine.takePhoto(this) { msg -> ui.post { toast(msg) } }
    }

    private fun setupPhoto() {
        val sp = v<Spinner>(R.id.photoMode)
        sp.adapter = spinnerAdapter(listOf("Fine JPEG - best quality (recommended)", "RAW (DNG) + JPEG - if the phone allows", "Frame grab - same as the video picture"))
        sp.setSelection(prefs.getInt("photoMode", 0).coerceIn(0, 2))
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) { prefs.edit().putInt("photoMode", pos).apply() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        try { shutterSound }  catch (_: Throwable) {}
        v<View>(R.id.btnPhoto).setOnClickListener { snapPhoto() }
        v<View>(R.id.btnFsPhoto).setOnClickListener { snapPhoto() }
    }

    private fun setupRecStore() {
        setupPhoto()
        showRecStore()
        v<View>(R.id.recStoreRow).setOnClickListener {
            AlertDialog.Builder(this).setTitle("Save recordings to")
                .setItems(arrayOf("Phone storage", "SD card or USB drive (choose a folder)")) { _, which ->
                    if (which == 0) { prefs.edit().putString("recStore", "phone").apply(); showRecStore() }
                    else try { pickRecFolder.launch(null) } catch (_: Exception) { toast("No file picker found on this phone") }
                }.setNegativeButton("Cancel", null).show()
        }
    }

    private fun setupAudio() {
        setupMics()
        setupRecStore()
        v<EditText>(R.id.bitrate).addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val m = s?.toString()?.toDoubleOrNull() ?: 2.5
                if (StreamEngine.streaming) StreamEngine.setLiveBitrate((m.coerceIn(0.3, 50.0) * 1000).toInt())
            }
        })
        val monSw = v<Switch>(R.id.monitorOn)
        monSw.isChecked = prefs.getBoolean("monitor", false)
        StreamEngine.audioMonitor(monSw.isChecked)
        monSw.setOnCheckedChangeListener { _, on ->
            StreamEngine.audioMonitor(on); prefs.edit().putBoolean("monitor", on).apply()
            if (on && Monitor.headphones(this) == null) toast("Plug in headphones to hear it (the speaker is never used)")
        }
        fun delayText(ms: Int) { v<TextView>(R.id.delayLabel).text = "Audio delay " + (if (ms > 0) "+" else "") + ms + " ms" }
        val ms0 = prefs.getInt("audioDelay", 0)
        v<SeekBar>(R.id.audioDelay).progress = ms0 / 10 + 50
        delayText(ms0)
        v<SeekBar>(R.id.audioDelay).setOnSeekBarChangeListener(simpleSeek { p -> val ms = (p - 50) * 10; prefs.edit().putInt("audioDelay", ms).apply(); delayText(ms); StreamEngine.audioOffset(ms) })
        v<Switch>(R.id.mute).setOnCheckedChangeListener { _, on -> StreamEngine.audioMute(on); prefs.edit().putBoolean("mute", on).apply() }
        v<Switch>(R.id.audioOn).setOnCheckedChangeListener { _, _ -> refreshAudioInfo() }
        v<Spinner>(R.id.audioBitrate).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) { refreshAudioInfo() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        // voice presets (Natural / Clean voice / Studio / Radio / Church hall / Echo / Telephone)
        run {
            val sp = v<Spinner>(R.id.audioPreset)
            sp.adapter = spinnerAdapter(AudioFx.names)
            val p0 = prefs.getInt("fxPreset", 0).coerceIn(0, AudioFx.names.size - 1)
            val a0 = prefs.getInt("fxAmount", 50)
            AudioFx.preset = p0; AudioFx.amount = a0 / 100f
            sp.setSelection(p0)
            v<SeekBar>(R.id.audioFxAmount).progress = a0
            v<TextView>(R.id.audioFxLabel).text = "Effect amount $a0%"
            v<TextView>(R.id.audioPresetNote).text = AudioFx.notes[p0]
            v<View>(R.id.audioFxAmount).visibility = if (p0 == 0 || p0 == 6) View.GONE else View.VISIBLE
            v<View>(R.id.audioFxLabel).visibility = if (p0 == 0 || p0 == 6) View.GONE else View.VISIBLE
            sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(pr: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    AudioFx.preset = pos; prefs.edit().putInt("fxPreset", pos).apply()
                    v<TextView>(R.id.audioPresetNote).text = AudioFx.notes[pos]
                    val vis = if (pos == 0 || pos == 6) View.GONE else View.VISIBLE
                    v<View>(R.id.audioFxAmount).visibility = vis; v<View>(R.id.audioFxLabel).visibility = vis
                }
                override fun onNothingSelected(pr: AdapterView<*>?) {}
            }
            v<SeekBar>(R.id.audioFxAmount).setOnSeekBarChangeListener(simpleSeek { q ->
                AudioFx.amount = q / 100f; prefs.edit().putInt("fxAmount", q).apply()
                v<TextView>(R.id.audioFxLabel).text = "Effect amount $q%"
            })
        }
        v<SeekBar>(R.id.gain).setOnSeekBarChangeListener(simpleSeek { p ->
            val g = p / 50f                                   // 0 .. 2.0x, centre = unchanged
            v<TextView>(R.id.gainLabel).text = "Microphone gain ${(g * 100).toInt()}%"
            StreamEngine.audioGain(g)
            prefs.edit().putInt("gain", p).apply()
        })
    }

    private fun refreshAudioInfo() {
        val on = v<Switch>(R.id.audioOn).isChecked
        val kbps = audioRates[v<Spinner>(R.id.audioBitrate).selectedItemPosition.coerceIn(0, audioRates.size - 1)]
        v<TextView>(R.id.audioInfo).text = buildString {
            append("Format: AAC-LC, 48 kHz stereo, $kbps kbps\n")
            append("Source: phone microphone (video-tuned “camcorder” input)\n")
            append("Sync: audio and video share one clock, in the stream and in the recording\n")
            append(if (on) "Audio is ON for the next stream / recording" else "Audio is OFF — streams and recordings will have no sound")
        }
        refreshAudioLive()
    }

    private val meter = AudioMeter()
    private var quietSince = 0L

    private fun refreshAudioLive() {
        val engineOn = StreamEngine.hasAudioPipeline()
        val bar = v<ProgressBar>(R.id.levelBar)
        val t = v<TextView>(R.id.levelText)
        val hb = v<ProgressBar>(R.id.homeLevel)
        val ht = v<TextView>(R.id.homeLevelText)
        val micIdx = v<Spinner>(R.id.micSource).selectedItemPosition
        val dev = micDevices.getOrNull(micIdx)
        val micName = if (dev == null) "phone microphone" else micLabel(dev)
        var raw = 0f
        val want = v<Switch>(R.id.audioOn).isChecked
        if (engineOn) {
            if (meter.active) meter.stop()
            raw = Math.sqrt(StreamEngine.audioLevel().toDouble()).toFloat()
        } else if (want && ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED && !StreamEngine.streaming) {
            val id = dev?.id ?: 0
            meter.ctx = applicationContext
            meter.monitor = prefs.getBoolean("monitor", false)
            if (!meter.active || meter.deviceId != id) meter.start(dev)
            meter.gain = prefs.getInt("gain", 50) / 50f
            raw = Math.sqrt(meter.level.toDouble()).toFloat()
        } else {
            if (meter.active) meter.stop()
            levelSmooth = 0f; bar.progress = 0; hb.progress = 0
            val msg = if (!want) "Audio is switched off (Audio tab)" else "Allow the microphone to see the level"
            t.text = msg; ht.text = msg
            return
        }
        levelSmooth = if (raw > levelSmooth) raw else levelSmooth * 0.8f + raw * 0.2f
        val pct = (levelSmooth * 100).toInt().coerceIn(0, 100)
        bar.progress = pct; hb.progress = pct
        val now = System.currentTimeMillis()
        if (levelSmooth > 0.04f) quietSince = 0L else if (quietSince == 0L) quietSince = now
        val txt = when {
            StreamEngine.muted -> "Muted"
            levelSmooth > 0.95f -> "Too loud - lower the gain to about ${(prefs.getInt("gain", 50) * 2 * 0.6f).toInt().coerceIn(10, 100)}% ($micName)"
            quietSince != 0L && now - quietSince > 4000 -> "No sound detected from $micName - check the mic, cable or gain"
            else -> "Sound OK - $micName"
        }
        val inUsed = if (engineOn) StreamEngine.audioRouted() else meter.routed
        val bt = if (dev?.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO && BtSco.status.isNotBlank()) "\n" + BtSco.status else ""
        t.text = txt + (if (inUsed.isNotBlank()) "\nInput really used by Android: $inUsed" else "") + bt; ht.text = txt
        v<TextView>(R.id.monitorNote).text = if (prefs.getBoolean("monitor", false)) Monitor.status.ifBlank { "Starting..." }
            else "Plays what is being sent and recorded. Headphones only, never the speaker."
        val col = when { StreamEngine.muted -> R.color.text_secondary; levelSmooth > 0.97f -> R.color.red_dot; else -> R.color.text_secondary }
        ht.setTextColor(ContextCompat.getColor(this, col))
    }

    // ------------------------------------------------------------------ Recordings

    private fun refreshRecordingsCount() {
        Thread {
            val n = RecordingLibrary.list(applicationContext).size
            ui.post {
                v<TextView>(R.id.recordingsSub).text =
                    if (n == 0) "View and manage your saved videos." else "$n saved video${if (n == 1) "" else "s"} — view and manage"
            }
        }.start()
    }

    private fun loadRecordings() {
        Thread {
            val items = RecordingLibrary.list(applicationContext)
            ui.post { showRecordings(items) }
        }.start()
    }

    private fun showRecordings(items: List<RecItem>) {
        val list = v<LinearLayout>(R.id.recList)
        list.removeAllViews()
        v<View>(R.id.recEmpty).visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        v<TextView>(R.id.recordingsSub).text =
            if (items.isEmpty()) "View and manage your saved videos." else "${items.size} saved video${if (items.size == 1) "" else "s"} — view and manage"
        val inflater = LayoutInflater.from(this)
        val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        for (it in items) {
            val row = inflater.inflate(R.layout.item_recording, list, false)
            row.findViewById<TextView>(R.id.itemName).text = it.name
            val dur = if (it.durationMs > 0) fmtTime(it.durationMs / 1000) else "--:--"
            row.findViewById<TextView>(R.id.itemMeta).text =
                "$dur · ${"%.1f".format(it.sizeBytes / 1048576.0)} MB\n${df.format(Date(it.addedSec * 1000))}"
            row.findViewById<View>(R.id.itemPlay).setOnClickListener { _ -> playVideo(it) }
            row.findViewById<View>(R.id.itemShare).setOnClickListener { _ -> shareVideo(it) }
            row.findViewById<View>(R.id.itemDelete).setOnClickListener { _ ->
                AlertDialog.Builder(this).setTitle("Delete this recording?").setMessage(it.name)
                    .setPositiveButton("Delete") { _, _ ->
                        if (RecordingLibrary.delete(this, it)) { loadRecordings() } else toast("Could not delete (use the Gallery app)")
                    }.setNegativeButton("Cancel", null).show()
            }
            val thumb = row.findViewById<ImageView>(R.id.itemThumb)
            Thread {
                val bmp = RecordingLibrary.thumbnail(applicationContext, it)
                if (bmp != null) ui.post { thumb.setImageBitmap(bmp) }
            }.start()
            list.addView(row)
        }
    }

    private fun playVideo(it: RecItem) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(it.uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) { toast("No video player found") }
    }

    private fun shareVideo(it: RecItem) {
        val send = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, it.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share recording"))
    }

    // ------------------------------------------------------------------ About

    private fun fillAbout() {
        val pi = try { packageManager.getPackageInfo(packageName, 0) } catch (_: Exception) { null }
        v<TextView>(R.id.aboutVersion).text = "Version ${pi?.versionName ?: "?"}"
        v<TextView>(R.id.aboutDevice).text = "${Build.MANUFACTURER} ${Build.MODEL}\nAndroid ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
            "${cams.size} camera${if (cams.size == 1) "" else "s"} usable for streaming"
        v<TextView>(R.id.aboutVersion).text = "Version ${pi?.versionName ?: "?"} (build ${if (Build.VERSION.SDK_INT >= 28) pi?.longVersionCode else pi?.versionCode})"
        v<TextView>(R.id.aboutLog).text = Diag.text()
        v<View>(R.id.copyLog).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Groove CamLink log",
                "Groove CamLink ${pi?.versionName}\n${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE}\n${Diag.text()}"))
            toast("Log copied")
        }
        val ips = StreamEngine.localAddresses()
        v<TextView>(R.id.aboutIps).text = if (ips.isEmpty()) "No network connection" else ips.joinToString("\n")
        Thread {
            val txt = try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals("video/hevc", true) || t.equals("video/avc", true) } }
                    .joinToString("\n") { ci ->
                        val kinds = ci.supportedTypes.filter { it.equals("video/hevc", true) || it.equals("video/avc", true) }
                            .joinToString(" + ") { if (it.contains("hevc", true)) "HEVC" else "H.264" }
                        "${ci.name}  ($kinds${if (ci.isHardwareAccelerated) ", hardware" else ", software"})"
                    }
            } catch (_: Exception) { "" }
            ui.post { v<TextView>(R.id.aboutCodecs).text = txt.ifEmpty { "Could not read the encoder list" } }
        }.start()
    }

    // ------------------------------------------------------------------ pairing / control

    private fun currentHub(): String = text(R.id.hubHost).ifEmpty { text(R.id.host) }

    /** Control channel runs whenever the app is open so the hub can sync clocks before streaming starts. */
    private fun startControl() {
        if (!hasPerms() || conn == Conn.LIVE) return
        StreamEngine.ensureControl(this, currentHub(), ctlPort, text(R.id.hubPin),
            text(R.id.camName).ifEmpty { text(R.id.streamId).ifEmpty { "cam1" } }, conn.mode, text(R.id.port).toIntOrNull() ?: 5000)
    }

    /** groove://pair?name=..&mode=..&host=..&port=..&ctl=..&latency=..&pass=..&pin=.. */
    private fun applyPairing(raw: String) {
        val u = try { Uri.parse(raw.trim()) } catch (_: Exception) { return }
        if (u.scheme != "groove" || u.host != "pair") { toast("Not a Groove CamLink pairing code"); return }
        val c = when (u.getQueryParameter("mode")) {
            "srt-listener" -> Conn.SRT_LISTEN; "srt-caller" -> Conn.SRT_CALL; "bonded" -> Conn.BONDED; else -> Conn.WIFI
        }
        conn = c
        u.getQueryParameter("name")?.let { v<EditText>(R.id.streamId).setText(it); v<EditText>(R.id.camName).setText(it) }
        val host = u.getQueryParameter("host").orEmpty()
        v<EditText>(R.id.host).setText(host)
        v<EditText>(R.id.hubHost).setText("")
        if (c == Conn.SRT_CALL || c == Conn.BONDED) u.getQueryParameter("port")?.let { v<EditText>(R.id.port).setText(it) }
        u.getQueryParameter("latency")?.takeIf { it.isNotEmpty() }?.let { v<EditText>(R.id.latency).setText(it) }
        v<EditText>(R.id.passphrase).setText(u.getQueryParameter("pass").orEmpty())
        v<EditText>(R.id.hubPin).setText(u.getQueryParameter("pin").orEmpty())
        ctlPort = u.getQueryParameter("ctl")?.toIntOrNull() ?: Control.DEFAULT_HUB_PORT
        prefs.edit().putInt("ctl", ctlPort).apply()
        refreshConn()
        savePrefs()
        startControl()
        pairingPending = true
        // Make the result impossible to miss: open the pairing card and confirm in a dialog.
        runOnUiThread {
            val body = v<View>(R.id.hubBody)
            if (body.visibility != View.VISIBLE) v<View>(R.id.hubHead).performClick()
            android.app.AlertDialog.Builder(this)
                .setTitle("✔ Paired successfully")
                .setMessage("Camera name: ${text(R.id.camName)}\nHub: ${currentHub().ifEmpty { "(this phone will wait for the Hub)" }}\nMethod: ${conn.name.replace('_', ' ')}\n\nThe pairing card shows “Connected” once the Hub answers.")
                .setPositiveButton("OK", null).show()
        }
    }

    // ------------------------------------------------------------------ permissions

    private fun hasPerms() = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPerms() {
        val p = arrayListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 37) p += "android.permission.ACCESS_LOCAL_NETWORK"
        ActivityCompat.requestPermissions(this, p.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(rc: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(rc, perms, res)
        if (hasPerms()) { loadCameras(); restorePrefs(); startControl(); startPreviewIfPossible() }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------------ prefs

    private var skipSave = false

    private fun savePrefs() {
        if (skipSave) return
        prefs.edit()
            .putInt("conn", conn.ordinal).putInt("cam", v<Spinner>(R.id.camera).selectedItemPosition)
            .putString("res4", if (StreamEngine.hasCap) prefs.getString("res4", "1920x1080") else selectedSize().let { "${it.first}x${it.second}" }).putInt("fps", v<Spinner>(R.id.fps).selectedItemPosition)
            .putInt("codec2", v<Spinner>(R.id.codec).selectedItemPosition).putInt("orient", v<Spinner>(R.id.orient).selectedItemPosition)
            .putInt("abitrate", v<Spinner>(R.id.audioBitrate).selectedItemPosition)
            .putString("host", text(R.id.host)).putString("port", text(R.id.port))
            .putString("latency", text(R.id.latency)).putString("bitrate", text(R.id.bitrate))
            .putString("pass", text(R.id.passphrase)).putString("sid", text(R.id.streamId)).putString("cname", text(R.id.camName))
            .putBoolean("audio", v<Switch>(R.id.audioOn).isChecked)
            .putBoolean("abr", v<Switch>(R.id.adaptive).isChecked)
            .putString("hubHost", text(R.id.hubHost)).putString("hubPin", text(R.id.hubPin))
            .apply()
    }

    private fun restorePrefs() {
        conn = Conn.values()[prefs.getInt("conn", 0).coerceIn(0, Conn.values().size - 1)]
        if (cams.isNotEmpty()) {
            v<Spinner>(R.id.camera).setSelection(prefs.getInt("cam", 0).coerceIn(0, cams.size - 1))
            fillResolutions()
            val saved = prefs.getString("res4", null)
            val idx = shownSizes.indexOfFirst { "${it.first}x${it.second}" == saved }.takeIf { it >= 0 } ?: 0   // default: 1080p
            v<Spinner>(R.id.resolution).setSelection(idx)
        }
        v<Spinner>(R.id.fps).setSelection(prefs.getInt("fps", fpsOptions.indexOf(30).coerceAtLeast(0)).coerceIn(0, fpsOptions.size - 1))
        v<Spinner>(R.id.codec).setSelection(prefs.getInt("codec2", 1).coerceIn(0, 1))
        v<Spinner>(R.id.orient).setSelection(prefs.getInt("orient", 0).coerceIn(0, 4))
        StreamEngine.autoOffset = prefs.getInt("autoOff2", 0)
        v<Spinner>(R.id.audioBitrate).setSelection(prefs.getInt("abitrate", 1).coerceIn(0, audioRates.size - 1))
        v<EditText>(R.id.host).setText(prefs.getString("host", ""))
        v<EditText>(R.id.port).setText(prefs.getString("port", "5000"))
        v<EditText>(R.id.latency).setText(prefs.getString("latency", ""))
        v<EditText>(R.id.bitrate).setText(prefs.getString("bitrate", ""))
        v<EditText>(R.id.passphrase).setText(prefs.getString("pass", ""))
        v<EditText>(R.id.streamId).setText(prefs.getString("sid", ""))
        v<EditText>(R.id.camName).setText(prefs.getString("cname", ""))
        v<Switch>(R.id.audioOn).isChecked = prefs.getBoolean("audio", true)
        v<Switch>(R.id.adaptive).isChecked = prefs.getBoolean("abr", true)
        v<EditText>(R.id.hubHost).setText(prefs.getString("hubHost", ""))
        v<EditText>(R.id.hubPin).setText(prefs.getString("hubPin", ""))
        ctlPort = prefs.getInt("ctl", Control.DEFAULT_HUB_PORT)
        val g = prefs.getInt("gain", 50)
        v<SeekBar>(R.id.gain).progress = g
        v<TextView>(R.id.gainLabel).text = "Microphone gain ${(g / 50f * 100).toInt()}%"
        StreamEngine.audioGain(g / 50f)
        val m = prefs.getBoolean("mute", false)
        v<Switch>(R.id.mute).isChecked = m
        StreamEngine.audioMute(m)
    }
}
