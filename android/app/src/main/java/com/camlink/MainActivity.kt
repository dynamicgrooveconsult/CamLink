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
        StreamEngine.clearError()
        startControl()
        startPreviewIfPossible()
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
        StreamEngine.activityVisible = false
        if (fullscreen) setFullscreen(false)
        Thread { StreamEngine.releasePreviewIfIdle(); StreamEngine.releaseControlIfIdle() }.start()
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
            override fun onReceive(c: Context?, i: Intent?) {
                if (StreamEngine.streaming || !hasPerms()) return
                val keep = cams.getOrNull(v<Spinner>(R.id.camera).selectedItemPosition)?.id
                loadCameras()
                keep?.let { k -> cams.indexOfFirst { it.id == k }.takeIf { it >= 0 }?.let { v<Spinner>(R.id.camera).setSelection(it) } }
            }
        }
        val f = android.content.IntentFilter().apply { addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED) }
        try { if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbRx, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(usbRx, f) } catch (_: Exception) {}
        try { mgr.registerAvailabilityCallback(cb, android.os.Handler(android.os.Looper.getMainLooper())) } catch (_: Exception) {}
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
        v<View>(R.id.ltToggle).setOnClickListener {
            if (!Overlays.ltOn && Overlays.ltName.isBlank() && Overlays.ltTitle.isBlank()) { toast("Type a name or title first"); return@setOnClickListener }
            Overlays.ltOn = !Overlays.ltOn; Overlays.rebuild(applicationContext); refreshProd()
        }
        v<View>(R.id.tickerToggle).setOnClickListener {
            if (!Overlays.tickerOn && Overlays.tickerText.isBlank()) { toast("Type the ticker text first"); return@setOnClickListener }
            Overlays.tickerOn = !Overlays.tickerOn; Overlays.rebuild(applicationContext); refreshProd()
        }
        v<View>(R.id.logoPick).setOnClickListener { pickLogo.launch("image/*") }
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
        v<TextView>(R.id.logoCorner).text = "LOGO: " + listOf("TOP LEFT", "TOP RIGHT", "BOTTOM LEFT", "BOTTOM RIGHT")[Overlays.logoCorner]
    }

    private fun refreshHealth() {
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
        v<View>(R.id.destAdd).setOnClickListener { editDest(null) }
        v<View>(R.id.ytCreate).setOnClickListener { ytStart() }
        v<View>(R.id.btnGoLive).setOnClickListener { goLiveTap() }
        v<View>(R.id.fbCreate).setOnClickListener { fbStart() }
        v<View>(R.id.fbAccount).setOnClickListener { AlertDialog.Builder(this).setTitle("Facebook").setMessage("Sign out, or change the Facebook App ID / Client token?").setPositiveButton("Sign out") { _, _ -> FacebookApi.signOut(this); fbRefreshLabel() }.setNeutralButton("Change app ID") { _, _ -> fbAppDialog() }.setNegativeButton("Cancel", null).show() }
        fbRefreshLabel()
        refreshGoLive()
        v<View>(R.id.ytAccount).setOnClickListener { if (YouTubeApi.signedIn(this)) AlertDialog.Builder(this).setTitle("YouTube account").setMessage("Signed in. Sign out of YouTube in this app?").setPositiveButton("Sign out") { _, _ -> YouTubeApi.signOut(this); ytRefreshLabel() }.setNegativeButton("Cancel", null).show() }
        ytRefreshLabel()
        v<View>(R.id.schedSet).setOnClickListener { pickSchedule() }
        v<View>(R.id.schedClear).setOnClickListener { prefs.edit().remove("schedAt").apply(); toast("Schedule cleared") }
    }

    private var fbPage: FacebookApi.Page? = null
    @Volatile private var fbPolling = false

    private fun fbRefreshLabel() {
        v<TextView>(R.id.fbAccount).text = if (FacebookApi.signedIn(this)) "Facebook: signed in (tap here for options). Works for Facebook Pages." else "Facebook lives are created on a Page you manage (not a personal profile)."
    }

    private fun fbStart() {
        if (StreamEngine.streaming) { toast("Stop streaming first"); return }
        if (FacebookApi.appId(this).isBlank() || FacebookApi.clientToken(this).isBlank()) { fbAppDialog(); return }
        if (!FacebookApi.signedIn(this)) fbSignIn() else fbPickPage()
    }

    private fun fbAppDialog() {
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
                val c = FacebookApi.requestCode(this)
                fbPolling = true
                runOnUiThread {
                    val d = AlertDialog.Builder(this).setTitle("Sign in to Facebook")
                        .setMessage("1. Tap OPEN FACEBOOK below (or go to facebook.com/device).\n2. Log in and type this code:\n\n        ${c.userCode}\n\n3. Approve, then come back here. This window closes by itself.")
                        .setPositiveButton("OPEN FACEBOOK") { _, _ -> }
                        .setNegativeButton("Cancel") { _, _ -> fbPolling = false }
                        .setOnCancelListener { fbPolling = false }.create()
                    d.setOnShowListener { d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("code", c.userCode)); toast("Code copied")
                        openInBrowser(c.url)
                    } }
                    d.show()
                    Thread {
                        val end = System.currentTimeMillis() + c.expires * 1000L
                        try {
                            while (fbPolling && System.currentTimeMillis() < end) {
                                Thread.sleep(maxOf(c.interval, 5) * 1000L)
                                if (!fbPolling) break
                                if (FacebookApi.poll(this, c.code)) { fbPolling = false; runOnUiThread { d.dismiss(); fbRefreshLabel(); fbPickPage() }; return@Thread }
                            }
                            if (fbPolling) { fbPolling = false; runOnUiThread { d.dismiss(); toast("The code expired. Start again.") } }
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
                    if (pgs.isEmpty()) { AlertDialog.Builder(this).setTitle("No Facebook Page found").setMessage("Live videos are created on a Page you manage. Create a Page, or make sure you approved page access when signing in.").setPositiveButton("OK", null).show(); return@runOnUiThread }
                    AlertDialog.Builder(this).setTitle("Go live on which Page?").setItems(pgs.map { it.name }.toTypedArray()) { _, i -> fbPage = pgs[i]; fbCreateDialog() }.setNegativeButton("Cancel", null).show()
                }
            } catch (e: Exception) { runOnUiThread { FacebookApi.signOut(this); fbRefreshLabel(); AlertDialog.Builder(this).setTitle("Facebook").setMessage((e.message ?: "Failed") + "\n\nTap the Facebook button to sign in again.").setPositiveButton("OK", null).show() } }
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
        lay.addView(title); lay.addView(desc); lay.addView(when_)
        AlertDialog.Builder(this).setTitle("Create Facebook live on ${pg.name}").setView(lay)
            .setPositiveButton("Create") { _, _ ->
                val t = title.text.toString().trim().ifEmpty { "Live stream" }
                toast("Creating your live video on Facebook...")
                Thread {
                    try {
                        val r = FacebookApi.create(pg, t, desc.text.toString().trim(), startAt)
                        runOnUiThread {
                            dests = dests + Destinations0(java.util.UUID.randomUUID().toString().take(8), "Facebook", t + " (" + pg.name + ")", r.server, r.key, true, "fb:" + r.id + ":" + pg.token)
                            Destinations.save(prefs, dests); renderDests()
                            AlertDialog.Builder(this).setTitle("Your Facebook live is ready").setMessage("\"$t\" was created on ${pg.name} and added to your destinations with its stream key.\n\nPress START STREAMING, then GO LIVE.").setPositiveButton("OK", null).show()
                        }
                    } catch (e: Exception) { runOnUiThread { AlertDialog.Builder(this).setTitle("Could not create the live video").setMessage(e.message ?: "Unknown error").setPositiveButton("OK", null).show() } }
                }.start()
            }.setNegativeButton("Cancel", null).show()
    }

    // ---- GO LIVE / END from the phone (YouTube and Facebook events made by the app)
    private var glBusy = false
    private fun glLive() = prefs.getBoolean("glLive", false)

    private fun refreshGoLive() {
        val live = glLive()
        v<View>(R.id.btnGoLive).setBackgroundResource(if (live) R.drawable.bg_btn_green else R.drawable.bg_btn_purple)
        v<TextView>(R.id.btnGoLiveText).text = if (glBusy) "PLEASE WAIT..." else if (live) "LIVE - TAP TO END BROADCAST" else "GO LIVE (YouTube / Facebook)"
    }

    private fun goLiveTap() {
        if (glBusy) return
        val managed = dests.filter { it.enabled && it.ref.isNotEmpty() }
        if (managed.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Nothing to take live").setMessage("This button controls YouTube and Facebook events made with the CREATE buttons in the Live card. Other destinations (custom RTMP, Instagram, TikTok) go live by themselves as soon as video arrives.").setPositiveButton("OK", null).show(); return
        }
        val ending = glLive()
        if (!ending && !StreamEngine.streaming) { toast("Press START STREAMING first, wait a few seconds, then GO LIVE"); return }
        glBusy = true; refreshGoLive()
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
                            catch (e: Exception) { if (ending || ++tries >= 6) throw e; Thread.sleep(5000) }   // YouTube needs a few seconds of video first
                        }
                    } else if (pr[0] == "fb") {
                        if (ending) FacebookApi.end(pr[1], pr[2]) else FacebookApi.goLive(pr[1], pr[2])
                    }
                } catch (e: Exception) { problems.add("$nm: ${e.message}") }
            }
            runOnUiThread {
                glBusy = false
                if (problems.size < managed.size) prefs.edit().putBoolean("glLive", !ending).apply()
                refreshGoLive()
                if (problems.isNotEmpty()) AlertDialog.Builder(this).setTitle(if (ending) "Could not end everything" else "Could not go live everywhere").setMessage(problems.joinToString("\n\n")).setPositiveButton("OK", null).show()
                else toast(if (ending) "Broadcast ended" else "You are LIVE")
            }
        }.start()
    }

    private fun ytRefreshLabel() {
        v<TextView>(R.id.ytAccount).text = if (YouTubeApi.signedIn(this)) "YouTube: signed in (tap here to sign out)" else "Sign in once, then create events right here. Instagram and TikTok still use their own keys."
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
                .setNeutralButton("Change Client ID") { _, _ -> ytClientIdDialog() }
                .setNegativeButton("Cancel", null).show()
        } else ytCreateDialog()
    }

    private fun ytClientIdDialog() {
        val e = EditText(this).apply { hint = "xxxx.apps.googleusercontent.com"; setSingleLine(); setText(YouTubeApi.clientId(context)) }
        val box = LinearLayout(this).apply { setPadding(dp(18), dp(8), dp(18), 0); addView(e, LinearLayout.LayoutParams(-1, -2)) }
        AlertDialog.Builder(this).setTitle("Google Client ID").setMessage("Paste the Client ID from your Google Cloud project (Android type). You only do this once.").setView(box)
            .setPositiveButton("Save") { _, _ -> YouTubeApi.setClientId(this, e.text.toString()); if (e.text.isNotBlank()) ytStart() }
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
        lay.addView(title); lay.addView(desc); lay.addView(priv); lay.addView(when_)
        AlertDialog.Builder(this).setTitle("Create YouTube live event").setView(lay)
            .setPositiveButton("Create") { _, _ ->
                val t = title.text.toString().trim().ifEmpty { "Live stream" }
                val pr = listOf("public", "unlisted", "private")[priv.selectedItemPosition]
                toast("Creating your event on YouTube...")
                Thread {
                    try {
                        val r = YouTubeApi.create(this, t, desc.text.toString().trim(), pr, startAt)
                        runOnUiThread {
                            dests = dests + Destinations0(java.util.UUID.randomUUID().toString().take(8), "YouTube", t, r.server, r.key, true, "yt:" + r.watchId)
                            Destinations.save(prefs, dests); renderDests()
                            AlertDialog.Builder(this).setTitle("Your YouTube event is ready")
                                .setMessage("\"$t\" was created and added to your destinations with its stream key.\n\nPress Start streaming here when you are ready - YouTube goes live automatically once it receives the video.")
                                .setPositiveButton("OK", null).show()
                        }
                    } catch (e: Exception) { runOnUiThread { AlertDialog.Builder(this).setTitle("Could not create the event").setMessage(e.message ?: "Unknown error").setPositiveButton("OK", null).show() } }
                }.start()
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
                if (StreamEngine.streaming) { toast("Stop streaming to change destinations"); sw.isChecked = d.enabled; return@setOnCheckedChangeListener }
                dests = dests.map { if (it.id == d.id) it.copy(enabled = on) else it }; Destinations.save(prefs, dests)
            }
            row.addView(col); row.addView(sw)
            row.setOnClickListener { editDest(d) }
            box.addView(row)
        }
    }

    private fun editDest(old: Destinations0?) {
        if (StreamEngine.streaming) { toast("Stop streaming to edit destinations"); return }
        val pad = dp(18)
        val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
        val plat = Spinner(this).apply { adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, Destinations.PLATFORMS) }
        val name = EditText(this).apply { hint = "Name (for example: Church YouTube)"; setSingleLine() }
        val server = EditText(this).apply { hint = "Server address (rtmp://…)"; setSingleLine() }
        val key = EditText(this).apply { hint = "Stream key"; setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val help = TextView(this).apply { textSize = 12f; setPadding(0, dp(6), 0, 0) }
        val paste = TextView(this).apply { text = "PASTE KEY FROM CLIPBOARD"; textSize = 13f; setPadding(0, dp(10), 0, dp(4)); setTextColor(ContextCompat.getColor(context, R.color.blue)); setTypeface(typeface, android.graphics.Typeface.BOLD) }
        paste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val t = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) key.setText(t) else toast("Clipboard is empty")
        }
        val open = TextView(this).apply { textSize = 13f; setPadding(0, dp(10), 0, dp(4)); setTextColor(ContextCompat.getColor(context, R.color.blue)); setTypeface(typeface, android.graphics.Typeface.BOLD) }
        open.setOnClickListener { guideToKey(Destinations.PLATFORMS[plat.selectedItemPosition]) }
        // Coming back from the platform with the key copied: fill it in automatically.
        var lastClip = ""
        val grabClip = {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val t = try { cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
            if (t.isNotEmpty() && t != lastClip && key.text.isBlank() && t.none { it.isWhitespace() } && t.length in 8..400) {
                lastClip = t
                val m = Regex("^(rtmps?://[^/]+/[^/]+)/(.+)$").find(t)
                if (m != null) { server.setText(m.groupValues[1]); key.setText(m.groupValues[2]) } else if (!t.contains("://")) key.setText(t) else server.setText(t)
                toast("Pasted from your clipboard - check it looks right, then Save")
            }
        }
        lay.viewTreeObserver.addOnWindowFocusChangeListener { has -> if (has) grabClip() }
        lay.addView(plat); lay.addView(name); lay.addView(server); lay.addView(key); lay.addView(paste); lay.addView(open); lay.addView(help)
        var lastPreset = ""
        plat.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val p0 = Destinations.PLATFORMS[pos]
                help.text = Destinations.hint(p0)
                open.text = "GET YOUR " + p0.uppercase() + " STREAM KEY"
                if (server.text.isBlank() || server.text.toString() == lastPreset) server.setText(Destinations.preset(p0))
                lastPreset = Destinations.preset(p0)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        if (old != null) {
            name.setText(old.name); server.setText(old.server); key.setText(old.key)
            plat.setSelection(Destinations.PLATFORMS.indexOf(old.platform).coerceAtLeast(0))
        }
        val b = AlertDialog.Builder(this).setTitle(if (old == null) "Add destination" else "Edit destination").setView(lay)
            .setPositiveButton("Save") { _, _ ->
                val pf = Destinations.PLATFORMS[plat.selectedItemPosition]
                var srv = server.text.toString().trim(); var k = key.text.toString().trim()
                if (k.isEmpty() && Regex("^rtmps?://[^/]+/[^/]+/.+").containsMatchIn(srv)) {       // whole address pasted into the server box
                    k = srv.substringAfterLast('/'); srv = srv.substringBeforeLast('/')
                }
                val d = Destinations0(old?.id ?: java.util.UUID.randomUUID().toString().take(8), pf, name.text.toString().trim(), srv, k, old?.enabled ?: true, old?.ref ?: "")
                dests = if (old == null) dests + d else dests.map { if (it.id == old.id) d else it }
                Destinations.save(prefs, dests); renderDests()
            }.setNegativeButton("Cancel", null)
        if (old != null) b.setNeutralButton("Delete") { _, _ -> dests = dests.filter { it.id != old.id }; Destinations.save(prefs, dests); renderDests() }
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
        v<View>(R.id.btnRotate).setOnClickListener {
            StreamEngine.rotateQuarter()
            prefs.edit().putInt("autoOff2", StreamEngine.autoOffset).apply()
            v<Spinner>(R.id.orient).setSelection(StreamEngine.orientMode.coerceIn(0, 4))
            toast("Picture rotated")
        }
        // Tapping the status pill when it says Error clears the message and restarts the preview.
        v<View>(R.id.readyPill).setOnClickListener {
            if (StreamEngine.error != null && !StreamEngine.streaming && !StreamEngine.recording) {
                StreamEngine.clearError()
                startPreviewIfPossible()
            }
        }
        v<View>(R.id.btnFsClose).setOnClickListener { setFullscreen(false) }

        v<View>(R.id.btnStream).setOnClickListener { if (StreamEngine.streaming) stopStreaming() else startStreaming() }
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

    private fun defaultMbps(w: Int, h: Int) = when { w >= 3840 -> 20.0; w >= 2560 -> 12.0; w >= 1920 -> 6.0; else -> 4.0 }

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
        v<View>(R.id.navAbout).setOnClickListener { showPage(Page.ABOUT) }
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
                if (p === camSpin) fillResolutions()
                if (first) { first = false; return }
                refreshPreviewConfig()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        camSpin.onItemSelectedListener = onChange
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

    private fun refreshMics() {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val ext = am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).filter {
            it.type in listOf(android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_LINE_ANALOG,
                android.media.AudioDeviceInfo.TYPE_LINE_DIGITAL, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        }
        val sp = v<Spinner>(R.id.micSource)
        val keepKey = (micDevices.getOrNull(sp.selectedItemPosition)?.let { micLabel(it) }) ?: prefs.getString("micPref", "")
        micDevices = listOf<android.media.AudioDeviceInfo?>(null) + ext
        sp.adapter = spinnerAdapter(listOf("Phone microphone (built-in)") + ext.map { micLabel(it) })
        val idx = ext.indexOfFirst { micLabel(it) == keepKey }
        sp.setSelection(if (idx >= 0) idx + 1 else 0)
        val usb = ext.count { it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE || it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET }
        if (usb >= 1) v<TextView>(R.id.micNote).text = "Android lets only ONE USB audio device be active at a time (the one plugged in last wins). For two mics at once, use one USB plus one 3.5 mm or Bluetooth mic."
    }

    private fun setupMics() {
        refreshMics()
        v<Spinner>(R.id.micSource).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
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
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        am.registerAudioDeviceCallback(object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(a: Array<out android.media.AudioDeviceInfo>?) { refreshMics() }
            override fun onAudioDevicesRemoved(a: Array<out android.media.AudioDeviceInfo>?) { refreshMics() }
        }, ui)
    }

    private fun setupAudio() {
        setupMics()
        v<Switch>(R.id.mute).setOnCheckedChangeListener { _, on -> StreamEngine.audioMute(on); prefs.edit().putBoolean("mute", on).apply() }
        v<Switch>(R.id.audioOn).setOnCheckedChangeListener { _, _ -> refreshAudioInfo() }
        v<Spinner>(R.id.audioBitrate).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) { refreshAudioInfo() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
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
            if (!meter.active || meter.deviceId != id) meter.start(dev)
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
            levelSmooth > 0.97f -> "Too loud - lower the gain ($micName)"
            quietSince != 0L && now - quietSince > 4000 -> "No sound detected from $micName - check the mic, cable or gain"
            else -> "Sound OK - $micName"
        }
        t.text = txt; ht.text = txt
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
                val bmp = try { contentResolver.loadThumbnail(it.uri, Size(320, 180), null) } catch (_: Exception) { null }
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
