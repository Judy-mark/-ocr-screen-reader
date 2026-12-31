package com.example.screenreader

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.SharedPreferences
import android.content.Intent
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioTrack
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.media.AudioAttributes
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class ReaderService : AccessibilityService() {
    private lateinit var wm: WindowManager
    private lateinit var btn: TextView
    private lateinit var overlay: SelView
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var olp: WindowManager.LayoutParams
    private val ocr by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val main = Handler(Looper.getMainLooper())
    private val dispatchDelay = 20L          // ms between freeing the touch and sending it to the app
    private val longReplayMs = 600L          // length of the long press sent to the app
    private var paused = false
    private var btnBg: GradientDrawable? = null
    private val IDLE_COLOR = 0xFFFF6D00.toInt()      // bright orange, easy to see
    private val ARMED_COLOR = 0xFF00E676.toInt()     // bright green while waiting for your tap
    private val OCR_COLOR = 0xFF2979FF.toInt()       // bright blue while OCR is on (in games)
    private var checkedPkg: String? = null
    private var inGame = false
    private val gameCat = HashMap<String, Boolean>()
    private val prefs by lazy { getSharedPreferences("sr", Context.MODE_PRIVATE) }
    private val readImages get() = prefs.getBoolean("read_images", false) || (inGame && prefs.getBoolean("auto_ocr_games", true))   // off = text data only, on = OCR only
    private val alwaysOn = false       // always-on mode was removed; an old saved setting is ignored
    private var selecting = false
    private var quiet = false          // armed but not tinted yet, so the first screenshot is clean
    private var preAt = 0L
    private var wantArea: Rect? = null
    private var selX = 0f
    private var selY = 0f
    private val selectTimeout = Runnable { disarm() }
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        main.post { applyEvents(); updateGame(); applyMode(); applyStyle(); if (key == "google_fil" || (key == "rate" && p.getInt("rate", 0) == 0)) initTts() }
    }

    // ---------------- TTS (follows the system default engine) ----------------
    private var tts: TextToSpeech? = null
    private var engine: String? = null
    private var ready = false
    private var pending: String? = null
    private fun curEngine(): String? =
        if (prefs.getBoolean("google_fil", false)) "com.google.android.tts"
        else Settings.Secure.getString(contentResolver, "tts_default_synth")
    private fun initTts() {
        ready = false
        engine = curEngine()
        tts?.shutdown()
        tts = TextToSpeech(this, TextToSpeech.OnInitListener { st ->
            if (st == TextToSpeech.SUCCESS) {
                // Speak on the accessibility volume stream (like TalkBack / Select to Speak)
                tts?.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                if (prefs.getBoolean("google_fil", false) &&
                    (tts?.setLanguage(java.util.Locale("fil", "PH")) ?: -1) < TextToSpeech.LANG_AVAILABLE)
                    toast("Download the Filipino voice in Speech Services by Google")
                ready = true
                pending?.let { say(it) }; pending = null
            } else toast("TTS error: check your Text-to-speech settings")
        }, engine)
    }
    private val voice by lazy { SherpaVoice() }

    private fun isTalking() = tts?.isSpeaking == true || (prefs.getBoolean("builtin_tts", false) && voice.isSpeaking)

    private fun stopSpeech() {
        tts?.stop()
        if (prefs.getBoolean("builtin_tts", false)) voice.stop()
    }

    private fun say(t: String) {
        if (prefs.getBoolean("builtin_tts", false) && !prefs.getBoolean("google_fil", false) && SherpaVoice.isDownloaded(this)) {
            tts?.stop()
            lastSpoke = System.currentTimeMillis()
            val k = prefs.getInt("rate", 0)
            voice.speak(this, t, if (k > 0) 0.4f + 0.1f * k else 1f, Runnable { main.post { sayWithPhone(t) } })
        } else sayWithPhone(t)
    }

    private fun sayWithPhone(t: String) {
        val k = prefs.getInt("rate", 0)
        if (k > 0) tts?.setSpeechRate(0.4f + 0.1f * k)   // 0 = follow system
        lastSpoke = System.currentTimeMillis()
        var rest = t
        var mode = TextToSpeech.QUEUE_FLUSH
        val max = TextToSpeech.getMaxSpeechInputLength() - 1
        while (rest.isNotEmpty()) {
            var cut = rest.length
            if (cut > max) cut = rest.lastIndexOf(' ', max).takeIf { it > 0 } ?: max
            tts?.speak(rest.substring(0, cut), mode, null, "sr")
            rest = rest.substring(cut).trimStart()
            mode = TextToSpeech.QUEUE_ADD
        }
    }
    private var lastSpoke = 0L
    private var lastText = ""
    private var lastAt = 0L
    private fun speak(t: String) {
        // Spamming taps on the same text reads it only once
        val now = System.currentTimeMillis()
        if (t == lastText && (isTalking() || now - lastAt < 1500L)) return
        lastText = t; lastAt = now
        if (curEngine() != engine) { pending = t; initTts() }
        else if (!ready) pending = t
        else say(t)
    }

    // ---------------- floating button / overlay ----------------
    private fun applyStyle() {
        val size = prefs.getInt("size", 44)
        val px = (size * resources.displayMetrics.density).toInt()
        lp.width = px; lp.height = px
        btn.textSize = size * 0.45f
        btn.alpha = prefs.getInt("opacity", 90) / 100f
        if (btn.isAttachedToWindow) wm.updateViewLayout(btn, lp)
    }

    // Full-screen layer: invisible in always-on mode, yellow outline around the screen while "select to speak" is armed
    private inner class SelView(ctx: Context) : View(ctx) {
        var tint = false
        var rect: RectF? = null
        var cursor: android.graphics.PointF? = null
        private val d = ctx.resources.displayMetrics.density
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD600.toInt(); style = Paint.Style.STROKE; strokeWidth = 8f * d }
        private val box = Paint().apply { color = 0xFFFFD600.toInt(); style = Paint.Style.STROKE; strokeWidth = 6f }
        private val boxFill = Paint().apply { color = 0x55FFD600; style = Paint.Style.FILL }
        override fun onDraw(c: Canvas) {
            if (tint) {
                val h = border.strokeWidth / 2f
                c.drawRoundRect(h, h, width - h, height - h, 28f * d, 28f * d, border)
            }
            rect?.let { c.drawRect(it, boxFill); c.drawRect(it, box) }
            cursor?.let {
                val at = IntArray(2); getLocationOnScreen(at)
                c.drawCircle(it.x - at[0], it.y - at[1], 12f * d, boxFill)
                c.drawCircle(it.x - at[0], it.y - at[1], 12f * d, box)
                c.drawCircle(it.x - at[0], it.y - at[1], 2f * d, box)
            }
        }
    }

    private fun applyMode() {
        overlay.visibility = if ((alwaysOn && !paused) || selecting) View.VISIBLE else View.GONE
        overlay.tint = selecting && !quiet
        overlay.invalidate()
        btn.text = if (!alwaysOn) (if (selecting) "👆" else "🔊") else if (paused) "⏸" else "⏹"
        btnBg?.setColor(if (selecting) ARMED_COLOR else if (readImages) OCR_COLOR else IDLE_COLOR)
        val show = prefs.getBoolean("show_float", false) || (prefs.getBoolean("auto_games", true) && inGame)
        btn.visibility = if (show) View.VISIBLE else View.GONE
    }

    // Select to speak: tap the button, then tap text (or drag over an area). Nothing watches touches until then.
    private fun arm() {
        selecting = true
        overlay.rect = null
        // Start reading the whole screen right now, so the text is ready by the time you tap it
        token++; preOcr = null; ocrWant = false; wantArea = null
        cache = null                 // never answer from an older screen (e.g. before Control Center opened)
        refreshCache()
        quiet = false
        if (inGame && readImages) {
            val live = liveText()
            if (live != null) { preOcr = live; preAt = System.currentTimeMillis(); quiet = false }
            else { quiet = true; if (!ocrBusy) startOcr() }
        }
        applyMode()
        overlay.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
        main.removeCallbacks(selectTimeout)
        main.postDelayed(selectTimeout, 10000L)
    }

    // While armed, resting the mouse pointer on something reads it (works without Android 16)
    private var armedX = -100f
    private var armedY = -100f
    private val armedRead = Runnable { if (selecting) readAt(armedX, armedY) }

    private fun onArmedHover(e: MotionEvent): Boolean {
        if (!selecting || mouseReading || !e.isFromSource(android.view.InputDevice.SOURCE_MOUSE)) return false
        if (e.actionMasked != MotionEvent.ACTION_HOVER_MOVE) return false
        if (Math.hypot((e.rawX - armedX).toDouble(), (e.rawY - armedY).toDouble()) < 4) return true
        armedX = e.rawX; armedY = e.rawY
        main.removeCallbacks(armedRead)
        main.postDelayed(armedRead, 500L)          // wait until the pointer rests
        main.removeCallbacks(selectTimeout)
        main.postDelayed(selectTimeout, 10000L)
        return true
    }

    private fun disarm() {
        main.removeCallbacks(armedRead)
        armedX = -100f; armedY = -100f
        selecting = false
        endCursor()
        main.removeCallbacks(selectTimeout)
        overlay.rect = null
        applyMode()
    }

    private fun handleSelect(e: MotionEvent) {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> { selX = e.rawX; selY = e.rawY; main.removeCallbacks(selectTimeout) }
            MotionEvent.ACTION_MOVE -> {
                if (Math.hypot((e.rawX - selX).toDouble(), (e.rawY - selY).toDouble()) > tol()) {
                    overlay.rect = RectF(minOf(selX, e.rawX), minOf(selY, e.rawY), maxOf(selX, e.rawX), maxOf(selY, e.rawY))
                    overlay.invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                val r = overlay.rect
                val x = selX; val y = selY
                disarm()
                main.postDelayed({
                    if (r != null) readRect(Rect(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt()))
                    else readAt(x, y)
                }, if (readImages) 80L else 0L)
            }
            MotionEvent.ACTION_CANCEL -> disarm()
        }
    }

    // ---------------- touch state ----------------
    private var gsx = 0f; private var gsy = 0f; private var gex = 0f; private var gey = 0f; private var gt0 = 0L
    private var holding = false
    private var longReady = false
    private var dragPass = false
    private var gtMove = 0L
    private var ax = 0f
    private var ay = 0f
    private var token = 0
    private var preOcr: Text? = null
    private var ocrBusy = false
    private var ocrWant = false
    private var wantX = 0f
    private var wantY = 0f

    private val holdRun = Runnable { onHoldFire() }
    private val prefetchRun = Runnable { prefetch() }
    private val longRun = Runnable {
        longReady = true
        overlay.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
    }

    private fun tol() = prefs.getInt("slide_tol", 24) * resources.displayMetrics.density
    private fun holdMs() = prefs.getInt("hold_ms", 400).toLong()
    private fun longMs() = prefs.getInt("long_ms", 1000).toLong()
    private fun longOn() = prefs.getBoolean("long_press", true)

    private fun armHold(x: Float, y: Float) {
        ax = x; ay = y
        longReady = false
        main.removeCallbacks(holdRun)
        main.removeCallbacks(longRun)
        main.postDelayed(holdRun, holdMs())
        if (longOn()) main.postDelayed(longRun, longMs())
    }

    private fun cancelTimers() {
        main.removeCallbacks(holdRun)
        main.removeCallbacks(longRun)
        main.removeCallbacks(prefetchRun)
    }

    override fun onServiceConnected() {
        initTts()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        overlay = SelView(this)
        overlay.setOnTouchListener { _, e ->
            if (selecting) handleSelect(e) else handleAlwaysOn(e)
            true
        }
        overlay.setOnHoverListener { _, e -> onArmedHover(e) }
        olp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        // Cover the whole screen, including the status bar / camera cutout area in portrait
        olp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        wm.addView(overlay, olp)

        btn = TextView(this).apply {
            textSize = 20f; gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            val d = resources.displayMetrics.density
            btnBg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(IDLE_COLOR)
                setStroke((3 * d).toInt(), 0xFFFFFFFF.toInt())
            }
            background = btnBg
        }
        lp = WindowManager.LayoutParams(120, 120, TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = 0; y = 400
        }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var down = 0L
        btn.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false; down = System.currentTimeMillis() }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx; val dy = e.rawY - sy
                    if (Math.abs(dx) > 15 || Math.abs(dy) > 15) moved = true
                    if (moved) { lp.x = ox + dx.toInt(); lp.y = oy + dy.toInt(); wm.updateViewLayout(btn, lp) }
                }
                MotionEvent.ACTION_UP -> if (!moved && System.currentTimeMillis() - lastBtn > 300L) {
                    lastBtn = System.currentTimeMillis()
                    if (System.currentTimeMillis() - down > 600) onLongPress() else onTap()
                }
            }
            true
        }
        applyStyle()
        wm.addView(btn, lp)
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        applyEvents()
        updateGame()
        applyMode()

        // Navigation-bar accessibility button (same place as Select to Speak)
        accessibilityButtonController.registerAccessibilityButtonCallback(navCallback)
    }

    private var lastNavClick = 0L
    private var lastBtn = 0L
    private val navCallback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
        override fun onClicked(controller: AccessibilityButtonController) {
            if (prefs.getBoolean("use_nav", true)) navPress()
        }
    }

    // Shared by the navigation-bar button and the Ctrl key on a connected keyboard
    private fun navPress() {
        val now = System.currentTimeMillis()
        if (!prefs.getBoolean("nav_double", false)) {
            if (now - lastNavClick > 300L) { lastNavClick = now; onTap() }
            return
        }
        if (now - lastNavClick < 500L) {          // double press = read the whole screen (optional)
            lastNavClick = 0L
            if (selecting) disarm()
            stopSpeech()
            readWhole()
        } else {
            lastNavClick = now
            onTap()                               // single press = select to speak / stop reading
        }
    }

    // Ctrl pressed and released by itself (no other key in between) = navigation-bar button
    private var ctrlAlone = false

    private fun ctrlTap(e: KeyEvent) {
        val isCtrl = e.keyCode == KeyEvent.KEYCODE_CTRL_LEFT || e.keyCode == KeyEvent.KEYCODE_CTRL_RIGHT
        if (e.action == KeyEvent.ACTION_DOWN) {
            if (!isCtrl) ctrlAlone = false
            else if (e.repeatCount == 0) ctrlAlone = e.device?.isVirtual == false && !e.isAltPressed && !e.isShiftPressed && !e.isMetaPressed
        } else if (isCtrl) {
            if (ctrlAlone && !e.isCanceled && e.eventTime - e.downTime < 600L) navPress()
            ctrlAlone = false
        }
    }

    private fun handleAlwaysOn(e: MotionEvent) {
            val hold = prefs.getBoolean("hold_mode", true)
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    gsx = e.rawX; gsy = e.rawY; gex = gsx; gey = gsy; gt0 = System.currentTimeMillis()
                    holding = false; dragPass = false
                    token++; preOcr = null; ocrWant = false
                    if (hold) {
                        armHold(e.rawX, e.rawY)
                        main.removeCallbacks(prefetchRun)
                        main.postDelayed(prefetchRun, (holdMs() - 300).coerceAtLeast(0L))
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    gex = e.rawX; gey = e.rawY
                    if (hold && !dragPass && Math.hypot((e.rawX - ax).toDouble(), (e.rawY - ay).toDouble()) > tol()) {
                        if (!holding) cancelTimers()                                   // moved before the hold = swipe
                        else if (longReady) { dragPass = true; gtMove = System.currentTimeMillis() }   // long press, then slide
                        else armHold(e.rawX, e.rawY)                                   // exploring: read what is under the finger when it rests
                    }
                }
                MotionEvent.ACTION_UP -> {
                    gex = e.rawX; gey = e.rawY
                    cancelTimers()
                    if (hold && holding) onHoldRelease() else onGesture(!hold)
                }
                MotionEvent.ACTION_CANCEL -> cancelTimers()
            }
    }

    // ---------------- gestures ----------------
    private fun onGesture(read: Boolean) {
        val moved = Math.hypot((gex - gsx).toDouble(), (gey - gsy).toDouble()) > tol()
        val dur = (System.currentTimeMillis() - gt0).coerceIn(20L, 3000L)
        val sx = gsx; val sy = gsy; val ex = gex; val ey = gey
        if (moved) {
            replay(sx, sy, ex, ey, (dur / prefs.getInt("swipe_speed", 3)).coerceAtLeast(30L))
            return
        }
        if (read) readAt(sx, sy) else stopSpeech()   // reading never waits for the tap
        replay(sx, sy, sx, sy, dur)
    }

    private fun onHoldFire() {
        holding = true
        overlay.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
        readAt(ax, ay)
    }

    private fun onHoldRelease() {
        if (!longOn() || !longReady) return
        if (dragPass) replayLong(ax, ay, gex, gey, System.currentTimeMillis() - gtMove)
        else replayLong(ax, ay, ax, ay, 0L)
    }

    // Send a touch to the app underneath: free the overlay first, then inject the gesture
    private fun freeOverlay() {
        olp.flags = olp.flags or FLAG_NOT_TOUCHABLE
        wm.updateViewLayout(overlay, olp)
    }

    private fun restoreOverlay() {
        olp.flags = olp.flags and FLAG_NOT_TOUCHABLE.inv()
        if (overlay.isAttachedToWindow) wm.updateViewLayout(overlay, olp)
    }

    private fun replay(sx: Float, sy: Float, ex: Float, ey: Float, dur: Long) {
        freeOverlay()
        main.postDelayed({
            val path = Path().apply { moveTo(sx, sy); if (sx != ex || sy != ey) lineTo(ex, ey) }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, dur)).build()
            val ok = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { restoreOverlay() }
                override fun onCancelled(d: GestureDescription?) { restoreOverlay() }
            }, null)
            if (!ok) restoreOverlay()
        }, dispatchDelay)
    }

    // Long press in the app (hold, then optionally slide, then release)
    private fun replayLong(sx: Float, sy: Float, ex: Float, ey: Float, slideMs: Long) {
        freeOverlay()
        main.postDelayed({
            val p0 = Path().apply { moveTo(sx, sy) }
            val a = GestureDescription.StrokeDescription(p0, 0, longReplayMs, true)
            val ok = dispatchGesture(GestureDescription.Builder().addStroke(a).build(), object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) {
                    val p1 = Path().apply { moveTo(sx, sy); if (sx != ex || sy != ey) lineTo(ex, ey) }
                    val b = a.continueStroke(p1, 0, slideMs.coerceIn(20L, 600L), false)
                    val ok2 = dispatchGesture(GestureDescription.Builder().addStroke(b).build(), object : GestureResultCallback() {
                        override fun onCompleted(d2: GestureDescription?) { restoreOverlay() }
                        override fun onCancelled(d2: GestureDescription?) { restoreOverlay() }
                    }, null)
                    if (!ok2) restoreOverlay()
                }
                override fun onCancelled(d: GestureDescription?) { restoreOverlay() }
            }, null)
            if (!ok) restoreOverlay()
        }, dispatchDelay)
    }

    // ---------------- floating button ----------------
    private fun onTap() {
        if (isTalking()) { stopSpeech(); return }
        if (alwaysOn) return                     // always-on: the button only stops reading
        if (selecting) disarm() else arm()
    }

    private fun onLongPress() {
        if (alwaysOn) {
            paused = !paused
            stopSpeech()
            applyMode()
            toast(if (paused) "Paused" else "Tap-to-read resumed")
        } else readWhole()
    }

    private fun readWhole() {
        Thread {
            val items = buildItems(null, null)
            val useText = !readImages || items.count { !it.generic } >= 4
            val m = if (useText) joinLabels(items).ifBlank { null } else null
            main.post {
                if (m != null) speak(m)
                else if (!readImages) noText("No text found")
                else { btn.visibility = View.INVISIBLE; main.postDelayed({ captureAll() }, 200) }
            }
        }.start()
    }

    // ---------------- reading ----------------
    // 1) the text data apps provide (instant)  2) OCR on a screenshot (games, images)
    private fun readAt(x: Float, y: Float) {
        Thread {
            val ocrOn = readImages
            val items = freshCache() ?: buildItems(null, null)
            // in OCR mode, ignore made-up names and screen-sized labels so games still get OCR
            val m = itemAt(if (ocrOn) realText(items) else items, x.toInt(), y.toInt())
                ?: if (ocrOn) null else batteryAt(x, y)
            main.post {
                if (m != null) speak(m)
                else ocrRead(x, y)          // the app gave no text here: try OCR before beeping
            }
        }.start()
    }

    private fun realText(items: List<Item>): List<Item> {
        val d = resources.displayMetrics
        val half = d.widthPixels.toLong() * d.heightPixels / 2
        val icon = 96 * d.density
        return items.filter {
            val small = it.rect.width() <= icon && it.rect.height() <= icon
            (!it.generic || (!inGame && small)) && it.rect.width().toLong() * it.rect.height() < half
        }
    }

    private fun ocrRead(x: Float, y: Float) {
        val t = readyOcr()
        if (t != null) { speakPick(t, x, y); return }
        wantX = x; wantY = y; ocrWant = true
        if (!ocrBusy) startOcr()
    }

    private fun speakPick(t: Text, x: Float, y: Float) {
        val s = pick(t, x, y)
        if (!s.isNullOrBlank()) { speak(s); return }
        // nothing to OCR (an icon): fall back to its name, or the battery level
        Thread {
            val m = itemAt(freshCache() ?: buildItems(x.toInt(), y.toInt()), x.toInt(), y.toInt()) ?: batteryAt(x, y)
            main.post { if (m != null) speak(m) else noText("No text found there") }
        }.start()
    }

    // Started shortly before the hold time ends, so the result is ready when the hold fires
    private fun prefetch() {
        if (freshCache() == null) refreshCache()
        if (!readImages) return
        if (ocrBusy || preOcr != null) return
        startOcr()
    }

    private fun shot(done: (Bitmap?) -> Unit) {
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(r: ScreenshotResult) {
                val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                r.hardwareBuffer.close()
                done(bmp)
            }
            override fun onFailure(code: Int) { done(null) }
        })
    }

    private fun startOcr() {
        ocrBusy = true
        val tk = token
        shot { bmp ->
            quiet = false
            applyMode()
            if (bmp == null) {
                ocrBusy = false
                if (ocrWant || wantArea != null) { ocrWant = false; wantArea = null; toast("Could not read the screen") }
            } else {
                ocr.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { t ->
                        ocrBusy = false
                        if (tk == token) {
                            preOcr = t
                            preAt = System.currentTimeMillis()
                            if (ocrWant) { ocrWant = false; speakPick(t, wantX, wantY) }
                            val wa = wantArea
                            if (wa != null) { wantArea = null; speakRect(t, wa) }
                        }
                    }
                    .addOnFailureListener { ocrBusy = false; toast("OCR error") }
            }
        }
    }

    private fun captureAll() {
        shot { bmp ->
            applyMode()
            if (bmp != null) {
                ocr.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { t -> if (t.text.isBlank()) noText("No text found") else speak(t.text) }
                    .addOnFailureListener { toast("OCR error") }
            }
        }
    }

    // Text block nearest to the touch (within the search distance)
    private fun pick(t: Text, x: Float, y: Float): String? {
        var best: String? = null
        var bd = Float.MAX_VALUE
        for (b in t.textBlocks) {
            if (b.text.none { it.isLetterOrDigit() }) continue
            val r = b.boundingBox ?: continue
            val dx = maxOf(r.left - x, 0f, x - r.right)
            val dy = maxOf(r.top - y, 0f, y - r.bottom)
            val d = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (d < bd) { bd = d; best = b.text }
        }
        return if (bd <= prefs.getInt("radius", 120).toFloat()) best else null
    }

    // ---- fast lookup: a snapshot of every labelled item on screen, built in the background ----
    // A "group" is a row/card the user can tap (for example a chat in Messenger): its texts are read together
    private class Group(val rect: Rect, val label: String?)
    private class Item(val rect: Rect, val label: String, val win: Int, val group: Group?, val self: Boolean, val generic: Boolean, val system: Boolean)
    @Volatile private var cache: List<Item>? = null
    @Volatile private var cacheAt = 0L
    @Volatile private var cacheBuilding = false

    private fun freshCache(): List<Item>? = if (System.currentTimeMillis() - cacheAt < 12000L) cache else null

    private fun refreshCache() {
        if (cacheBuilding) return
        cacheBuilding = true
        Thread {
            try { val l = buildItems(null, null); cache = l; cacheAt = System.currentTimeMillis() }
            catch (e: Exception) {}
            finally { cacheBuilding = false }
        }.start()
    }

    // px/py given = only look inside nodes that contain that point (much faster than the whole tree)
    private fun buildItems(px: Int?, py: Int?): List<Item> {
        val items = ArrayList<Item>()
        var wi = 0
        for (root in roots()) {
            val w = wi
            // status bar / Control Center: their icon names count as real text, even in OCR mode
            val system = root.packageName?.contains("systemui") == true
            val youtube = root.packageName?.contains("youtube") == true
            fun walk(n: AccessibilityNodeInfo?, depth: Int, grp: Group?) {
                if (n == null || depth > 100 || !n.isVisibleToUser) return
                val r = Rect()
                n.getBoundsInScreen(r)
                if (grp == null && px != null && py != null && !r.isEmpty && !r.contains(px, py)) return
                val t = labelOf(n)
                var g = grp
                var self = false
                val dm = resources.displayMetrics
                val panel = r.width().toLong() * r.height() > dm.widthPixels.toLong() * dm.heightPixels / 4
                if (g == null && depth > 0 && n.isClickable && n.childCount > 0 && !panel) {
                    g = Group(Rect(r), t.takeIf { it.isNotBlank() })
                    self = true
                }
                // YouTube keeps the hidden player timer and seek bar in its data: leave those to OCR,
                // which only sees what is really on the screen
                if (youtube && (n.rangeInfo != null || isTimer(t))) {
                    for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1, g)
                    return
                }
                val name = t.ifBlank { fallbackName(n, r) }
                val panelTitle = panel && n.childCount > 0 && n.text.isNullOrBlank() && hasText(n, 0)
                val sbId = resources.getIdentifier("status_bar_height", "dimen", "android")
                val sbH = if (sbId > 0) resources.getDimensionPixelSize(sbId) else (28 * dm.density).toInt()
                val statusIcon = system && t.isBlank() && r.bottom <= sbH + 8 * dm.density
                if (name.isNotBlank() && !r.isEmpty && !panelTitle && !statusIcon) items.add(Item(r, name, w, g, self, t.isBlank() && !system, system))
                for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1, g)
            }
            walk(root, 0, null)
            wi++
        }
        return items
    }

    // Texts to speak, without repeating what a labelled row already says
    private fun joinLabels(list: List<Item>): String {
        val out = ArrayList<String>()
        val src = list.filter { (it.group?.label == null || it.self) && !it.label.startsWith("Unlabeled") }
            .sortedWith(compareBy<Item>({ it.rect.top / 30 }, { it.rect.left }))
        for (i in src) if (out.none { it.contains(i.label, true) }) out.add(i.label)
        return out.joinToString(". ")
    }

    // The item under the point, and if it is part of a tappable row, the whole row's text
    private fun itemAt(items: List<Item>, x: Int, y: Int): String? {
        var best: Item? = null
        var bestArea = Long.MAX_VALUE
        for (i in items) {
            if (!i.rect.contains(x, y)) continue
            val a = i.rect.width().toLong() * i.rect.height().toLong()
            val b = best
            if (b == null || i.win < b.win || (i.win == b.win && a < bestArea)) { best = i; bestArea = a }
        }
        val hit = best ?: return buttonAt(items, x, y) ?: nearest(items, x, y)
        val g = hit.group ?: return hit.label
        // apps: only the tapped text, unless "Read the whole row" is on
        if (!hit.system && !prefs.getBoolean("whole_row", false))
            return if (hit.label.startsWith("Unlabeled")) g.label ?: hit.label else hit.label
        g.label?.let { label ->
            if (!hit.system) return label
            val inside = items.filter { it.group === g && !it.self && !it.generic }.map { it.label }
            return (listOf(label) + inside.filter { !label.contains(it, true) }).distinct().joinToString(". ")
        }
        val d = resources.displayMetrics
        val big = g.rect.width().toLong() * g.rect.height() > 0.5 * d.widthPixels * d.heightPixels
        val members = items.filter { it.group === g }
        if (big || members.size > 12) return hit.label
        return joinLabels(members).ifBlank { hit.label }
    }

    // No text right under the finger, but inside a button or small row: read what that button says
    private fun buttonAt(items: List<Item>, x: Int, y: Int): String? {
        val g = items.mapNotNull { it.group }.filter { it.rect.contains(x, y) }
            .minByOrNull { it.rect.width().toLong() * it.rect.height() } ?: return null
        g.label?.let { return it }
        val members = items.filter { it.group === g }
        return if (members.size <= 3) joinLabels(members).ifBlank { null } else null
    }

    // The closest text within a small distance (32 dp) of the finger
    private fun nearest(items: List<Item>, x: Int, y: Int): String? {
        fun dist(r: Rect) = Math.hypot(maxOf(r.left - x, 0, x - r.right).toDouble(), maxOf(r.top - y, 0, y - r.bottom).toDouble())
        val i = items.filter { !it.label.startsWith("Unlabeled") }.minByOrNull { dist(it.rect) } ?: return null
        return if (dist(i.rect) <= 32 * resources.displayMetrics.density) i.label else null
    }

    // "1:23", "1:23 / 4:56" or "1 minute 23 seconds of 4 minutes"
    private fun isTimer(t: String) =
        t.matches(Regex("[-0-9:/ ]*[0-9]:[0-9]{2}[-0-9:/ ]*")) ||
        t.matches(Regex("(?i)(([0-9]+ (hours?|minutes?|seconds?)|of)[ ,]*)+"))

    // Battery level, for when the status bar battery has no readable text
    private fun batteryAt(x: Float, y: Float): String? {
        val d = resources.displayMetrics
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        val sb = if (id > 0) resources.getDimensionPixelSize(id) else (28 * d.density).toInt()
        if (y > sb + 8 * d.density || x < d.widthPixels * 0.4f) return null
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (lvl < 0 || sc <= 0) return null
        val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        return "Battery ${lvl * 100 / sc} percent" + if (chg) ", charging" else ""
    }

    // All windows on screen (app, status bar with battery/clock, navigation bar, popups), top-most first
    private fun roots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try {
            for (w in windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                val r = w.root ?: continue
                out.add(r)
            }
        } catch (e: Exception) {}
        if (out.isEmpty()) rootInActiveWindow?.let { out.add(it) }
        return out
    }

    // What the app itself says about an item (text, description, state). Blank if it gives no name.
    private fun labelOf(n: AccessibilityNodeInfo): String {
        val parts = ArrayList<String>()
        n.text?.toString()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        // like Select to Speak: in apps, visible text wins over the longer description (which often repeats the name)
        if (parts.isEmpty() || n.packageName?.contains("systemui") == true)
            n.contentDescription?.toString()?.takeIf { it.isNotBlank() && !parts.contains(it) }?.let { parts.add(it) }
        if (parts.isEmpty()) n.tooltipText?.toString()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        if (parts.isEmpty()) n.hintText?.toString()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        if (parts.isEmpty()) return ""
        stateOf(n)?.takeIf { !parts.contains(it) }?.let { parts.add(it) }
        return parts.joinToString(", ")
    }

    private fun stateOf(n: AccessibilityNodeInfo): String? {
        n.stateDescription?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
        @Suppress("DEPRECATION")
        if (n.isCheckable) return if (n.isChecked) "on" else "off"
        val g = n.rangeInfo ?: return null
        if (g.max <= g.min) return null
        return "${((g.current - g.min) * 100 / (g.max - g.min)).toInt()} percent"
    }

    // Like TalkBack: a button or icon with no text still gets announced
    private fun fallbackName(n: AccessibilityNodeInfo, r: Rect): String {
        val cls = n.className?.toString() ?: ""
        val icon = n.childCount == 0 && (cls.endsWith("ImageView") || cls.endsWith("ImageButton") || cls.endsWith("Button"))
        val control = n.isClickable || n.isLongClickable || n.isCheckable || n.rangeInfo != null
        if (!control && !icon) return ""
        if (hasText(n, 0)) return ""                 // its children are read instead
        val d = resources.displayMetrics
        if (r.width().toLong() * r.height() > d.widthPixels.toLong() * d.heightPixels / 4) return ""
        val name = idName(n) ?: if (!control) null
            else if (n.rangeInfo != null) "Slider" else "Unlabeled button"
        return listOfNotNull(name, stateOf(n)).joinToString(", ")
    }

    private fun hasText(n: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 4) return false
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            if (c.isVisibleToUser && (labelOf(c).isNotBlank() || hasText(c, depth + 1))) return true
        }
        return false
    }

    // A name made from the view id, looking inside the button too; generic ids are skipped
    private fun idName(n: AccessibilityNodeInfo, depth: Int = 0): String? {
        val id = n.viewIdResourceName?.substringAfterLast('/')
            ?.replace(Regex("^(ic|icon|btn|button|img|iv|ib)_"), "")
            ?.replace(Regex("[_\\-]+"), " ")?.trim()
        val dull = Regex("(?i)(icon|image|img|button|btn|view|bg|background|container|frame|layout|root|content|tile|[0-9 ])+")
        if (!id.isNullOrBlank() && !dull.matches(id)) return id
        if (depth < 3) for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            idName(c, depth + 1)?.let { return it }
        }
        return null
    }

    // Read everything inside a dragged area
    private fun readRect(area: Rect) {
        Thread {
            val ocrOn = readImages
            var items = freshCache() ?: buildItems(null, null)
            if (ocrOn) items = realText(items)
            val m = joinLabels(items.filter { Rect.intersects(it.rect, area) }).ifBlank { null }
                ?: itemAt(items, area.centerX(), area.centerY())
            main.post {
                if (m != null) speak(m)
                else ocrRect(area)
            }
        }.start()
    }

    private fun ocrRect(area: Rect) {
        val t = readyOcr()
        if (t != null) { speakRect(t, area); return }
        wantArea = area
        if (!ocrBusy) startOcr()
    }

    private fun speakRect(t: Text, area: Rect) {
        val lines = ArrayList<Pair<Rect, String>>()
        for (b in t.textBlocks) {
            for (l in b.lines) {
                val bb = l.boundingBox ?: continue
                if (Rect.intersects(area, bb)) lines.add(Pair(bb, l.text))
            }
        }
        if (lines.isEmpty()) { noText("No text found there"); return }
        lines.sortWith(compareBy<Pair<Rect, String>>({ it.first.top / 30 }, { it.first.left }))
        speak(lines.joinToString(" ") { it.second })
    }

    // Result of the optional live capture, if the screen has not changed since
    private fun liveText(): Text? = if (LiveOcr.running && !LiveOcr.dirty) LiveOcr.text else null

    // A recent OCR result we can use right away (live capture, or the one started when you armed/held)
    private fun readyOcr(): Text? {
        val live = liveText()
        if (live != null) return live
        return if (System.currentTimeMillis() - preAt < 4000L) preOcr else null
    }

    // Short C note (C5, 523 Hz) when there is nothing to read; follows the speech volume
    private fun beepC() {
        try {
            val rate = 44100
            val len = rate / 4                       // a quarter of a second
            val fade = rate / 100                    // 10 ms fade in and out, so it does not click
            val pcm = ShortArray(len) { i ->
                val env = minOf(1.0, i.toDouble() / fade, (len - 1 - i).toDouble() / fade)
                (Math.sin(2 * Math.PI * 523.25 * i / rate) * env * 0.6 * Short.MAX_VALUE).toInt().toShort()
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(len * 2)
                .build()
            track.write(pcm, 0, len)
            track.play()
            main.postDelayed({ track.release() }, 600L)
        } catch (e: Exception) {}
    }

    private fun noText(s: String) { beepC(); toast(s) }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    // Is the app in front a game? Android's game flag/category, apps you picked, or apps found automatically
    @Suppress("DEPRECATION")
    private fun isGame(pkg: String): Boolean {
        val picked = prefs.getStringSet("game_pkgs", emptySet()) ?: emptySet()
        if (pkg in picked) return true
        if (prefs.getBoolean("auto_detect", true) && pkg in (prefs.getStringSet("auto_found2", emptySet()) ?: emptySet())) return true
        return gameCat.getOrPut(pkg) {
            try {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                ai.category == ApplicationInfo.CATEGORY_GAME || (ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0
            } catch (e: Exception) { false }
        }
    }

    private fun homePkg(): String? = try {
        packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
    } catch (e: Exception) { null }

    // Apps that draw their own screen (most games) give almost no text data. Look once after the app opens.
    private fun scheduleDetect(pkg: String) {
        if (!prefs.getBoolean("auto_detect", true) || pkg == checkedPkg) return
        if (pkg == "com.android.systemui" || pkg == homePkg() || pkg == packageName) return
        checkedPkg = pkg
        main.postDelayed({ detect(pkg, false) }, 2500L)
    }

    // Number of labelled items in the app (up to 4), or null if the app is no longer readable
    private fun countText(pkg: String): Int? {
        var count = 0
        try {
            val root = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { it.root }.firstOrNull { it.packageName?.toString() == pkg } ?: return null
            fun walk(n: AccessibilityNodeInfo?, d: Int) {
                if (n == null || d > 40 || count >= 4) return
                if (n.isVisibleToUser && labelOf(n).isNotBlank()) count++
                for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
            }
            walk(root, 0)
        } catch (e: Exception) { return null }
        return count
    }

    // An app is marked as a game only if it has almost no text twice (not just on a loading screen)
    private fun detect(pkg: String, second: Boolean) {
        Thread {
            val count = countText(pkg)
            main.post {
                if (count == null) { if (checkedPkg == pkg) checkedPkg = null; return@post }
                val set = HashSet(prefs.getStringSet("auto_found2", emptySet()) ?: emptySet())
                val changed = when {
                    count >= 4 -> set.remove(pkg)
                    count <= 1 && second -> set.add(pkg)
                    count <= 1 -> { main.postDelayed({ detect(pkg, true) }, 5000L); false }
                    else -> false
                }
                if (changed) { prefs.edit().putStringSet("auto_found2", set).apply(); updateGame() }
            }
        }.start()
    }

    private fun updateGame() {
        if (!::btn.isInitialized) return
        var pkg: String? = null
        try {
            for (w in windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) { pkg = w.root?.packageName?.toString(); if (pkg != null) break }
            }
        } catch (e: Exception) {}
        val g = pkg != null && pkg != packageName && isGame(pkg)
        if (g != inGame) { inGame = g; applyMode() }
        // auto-found apps are checked again, so a wrong mark fixes itself
        val auto = prefs.getStringSet("auto_found2", emptySet()) ?: emptySet()
        if (pkg != null && (!g || pkg in auto)) scheduleDetect(pkg) else checkedPkg = null
    }

    // While it is speaking, the volume keys change the speech (accessibility) volume
    override fun onKeyEvent(e: KeyEvent): Boolean {
        val k = e.keyCode
        if (prefs.getBoolean("key_test", false) && e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0)
            toast("Key: " + KeyEvent.keyCodeToString(k) + (if (e.isCtrlPressed) " +Ctrl" else "") + (if (e.isAltPressed) " +Alt" else ""))
        val kbOn = prefs.getBoolean("kb_keys", true)
        if (kbOn) ctrlTap(e)          // never consumes the key, so Ctrl+C and the like still work
        // keyboard shortcuts: Ctrl+Alt+Space = on-screen cursor, Ctrl+Alt+F = mouse reading
        if (kbOn && e.isCtrlPressed && e.isAltPressed && (k == KeyEvent.KEYCODE_SPACE || k == KeyEvent.KEYCODE_F)) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                if (k == KeyEvent.KEYCODE_F) setMouseReading(!mouseReading)
                else if (padMode) disarm() else startCursor()   // armed by Ctrl: show the cursor, do not cancel
            }
            return true
        }
        if (cursorKey(e) || padShortcut(e)) return true
        // remember typing on a real (physical) keyboard
        if (e.device?.isVirtual == false && (e.isPrintingKey || k == KeyEvent.KEYCODE_SPACE || k == KeyEvent.KEYCODE_DEL))
            lastHardKey = System.currentTimeMillis()
        if ((k != KeyEvent.KEYCODE_VOLUME_UP && k != KeyEvent.KEYCODE_VOLUME_DOWN) || !prefs.getBoolean("vol_keys", true)) return false
        val active = isTalking() || System.currentTimeMillis() - lastSpoke < 5000L
        if (!active) return false
        if (e.action == KeyEvent.ACTION_DOWN) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.adjustStreamVolume(AudioManager.STREAM_ACCESSIBILITY,
                if (k == KeyEvent.KEYCODE_VOLUME_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI)
        }
        return true
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) updateGame()
        if (e?.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) speakTyping(e)
    }

    private var lastHardKey = 0L

    // ---------- on-screen cursor for keyboard and gamepad ----------
    private var padMode = false
    private var selectHeld = false
    private var stickX = 0f
    private var stickY = 0f

    private fun startCursor() {
        if (!selecting) arm()
        padMode = true
        val d = resources.displayMetrics
        overlay.cursor = android.graphics.PointF(d.widthPixels / 2f, d.heightPixels / 2f)
        // the overlay needs focus to receive the analog stick
        olp.flags = olp.flags and FLAG_NOT_FOCUSABLE.inv()
        wm.updateViewLayout(overlay, olp)
        overlay.isFocusableInTouchMode = true
        overlay.requestFocus()
        overlay.setOnGenericMotionListener { _, m -> onStick(m) }
        overlay.invalidate()
    }

    private fun endCursor() {
        if (!padMode) return
        padMode = false
        stickX = 0f; stickY = 0f
        main.removeCallbacks(stickTick)
        overlay.cursor = null
        olp.flags = olp.flags or FLAG_NOT_FOCUSABLE
        if (overlay.isAttachedToWindow) wm.updateViewLayout(overlay, olp)
    }

    private fun moveCursor(dx: Float, dy: Float) {
        val c = overlay.cursor ?: return
        val d = resources.displayMetrics
        c.x = (c.x + dx).coerceIn(0f, d.widthPixels - 1f)
        c.y = (c.y + dy).coerceIn(0f, d.heightPixels - 1f)
        main.removeCallbacks(selectTimeout)
        main.postDelayed(selectTimeout, 10000L)
        overlay.invalidate()
    }

    private fun onStick(m: MotionEvent): Boolean {
        if (!padMode || !m.isFromSource(android.view.InputDevice.SOURCE_JOYSTICK)) return false
        val x = m.getAxisValue(MotionEvent.AXIS_X)          // left stick
        val y = m.getAxisValue(MotionEvent.AXIS_Y)
        val move = Math.hypot(x.toDouble(), y.toDouble()) > 0.2          // ignore stick drift
        stickX = if (move) x else 0f
        stickY = if (move) y else 0f
        main.removeCallbacks(stickTick)
        if (move) stickTick.run()
        return true
    }

    private val stickTick = object : Runnable {
        override fun run() {
            if (!padMode || (stickX == 0f && stickY == 0f)) return
            val step = prefs.getInt("stick_speed", 10) * 1.5f * resources.displayMetrics.density
            moveCursor(stickX * step, stickY * step)
            main.postDelayed(this, 16L)
        }
    }

    // While the cursor is shown: arrows/D-pad move, Enter or A reads, Esc or B cancels
    private fun cursorKey(e: KeyEvent): Boolean {
        if (!padMode) return false
        val down = e.action == KeyEvent.ACTION_DOWN
        val step = prefs.getInt("stick_speed", 10) * 4f * resources.displayMetrics.density
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) moveCursor(-step, 0f)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) moveCursor(step, 0f)
            KeyEvent.KEYCODE_DPAD_UP -> if (down) moveCursor(0f, -step)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) moveCursor(0f, step)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BUTTON_A -> if (!down) {
                val c = overlay.cursor ?: return true
                val x = c.x; val y = c.y
                disarm()
                main.postDelayed({ readAt(x, y) }, 80L)
            }
            KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B -> if (!down) disarm()
            else -> return false
        }
        return true
    }

    // Gamepad: hold Select, then X = cursor, B = stop, Y = read the whole screen
    private fun padShortcut(e: KeyEvent): Boolean {
        if (!prefs.getBoolean("gamepad", false)) return false
        if (e.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) { selectHeld = e.action == KeyEvent.ACTION_DOWN; return false }
        val k = e.keyCode
        if (!selectHeld || (k != KeyEvent.KEYCODE_BUTTON_X && k != KeyEvent.KEYCODE_BUTTON_B && k != KeyEvent.KEYCODE_BUTTON_Y)) return false
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) when (k) {
            KeyEvent.KEYCODE_BUTTON_X -> if (selecting) disarm() else startCursor()
            KeyEvent.KEYCODE_BUTTON_B -> stopSpeech()
            else -> readWhole()
        }
        return true
    }

    // ---------- mouse reading (Android 16+): read what the pointer rests on ----------
    private var mouseReading = false          // never saved: always off after a restart
    private var mouseX = 0f
    private var mouseY = 0f
    private var lastHover: String? = null

    private fun setMouseReading(on: Boolean) {
        main.removeCallbacks(hoverRead)
        lastHover = null
        val info = serviceInfo ?: return
        try {
            if (android.os.Build.VERSION.SDK_INT < 36) throw UnsupportedOperationException()
            val source = if (on) android.view.InputDevice.SOURCE_MOUSE else 0
            // "observed" keeps the mouse working normally; if this call is missing, nothing is changed
            info.javaClass.getMethod("setObservedMotionEventSources", Int::class.javaPrimitiveType).invoke(info, source)
            info.motionEventSources = source
            serviceInfo = info
            mouseReading = on
            if (!on) hidePointer()
            say(if (on) "Mouse reading on" else "Mouse reading off")
        } catch (e: Exception) {
            say("Mouse reading is not supported on this phone")
        }
    }

    override fun onMotionEvent(e: MotionEvent) {
        if (!mouseReading) return
        showPointer(e.rawX, e.rawY)          // the system pointer is hidden while we watch the mouse
        if (selecting || e.actionMasked != MotionEvent.ACTION_HOVER_MOVE) return
        if (Math.hypot((e.rawX - mouseX).toDouble(), (e.rawY - mouseY).toDouble()) < 4) return
        mouseX = e.rawX; mouseY = e.rawY
        main.removeCallbacks(hoverRead)
        main.postDelayed(hoverRead, 500L)          // wait until the pointer rests
    }

    private var pointer: View? = null

    // Our own yellow pointer; touches and clicks pass through it
    private fun showPointer(x: Float, y: Float) {
        val size = (20 * resources.displayMetrics.density).toInt()
        val lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE or FLAG_LAYOUT_IN_SCREEN or FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = x.toInt() - size / 2
        lp.y = y.toInt() - size / 2
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val old = pointer
        if (old != null) { wm.updateViewLayout(old, lp); return }
        pointer = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x99FFD600.toInt())
                setStroke(size / 8, 0xFF000000.toInt())
            }
        }
        wm.addView(pointer, lp)
    }

    private fun hidePointer() {
        pointer?.let { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it) }
        pointer = null
    }

    private val hoverRead = Runnable {
        val x = mouseX.toInt(); val y = mouseY.toInt()
        Thread {
            val m = itemAt(buildItems(null, null), x, y)
            main.post {
                if (mouseReading && m != null && m != lastHover) speak(m)
                lastHover = m
            }
        }.start()
    }

    private fun sayTyped(t: String) {
        val k = prefs.getInt("rate", 0)
        val normal = if (k > 0) 0.4f + 0.1f * k
            else Settings.Secure.getInt(contentResolver, "tts_default_rate", 100) / 100f
        tts?.setSpeechRate(normal * 1.4f)
        lastSpoke = System.currentTimeMillis()
        tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "typing")
        tts?.setSpeechRate(normal)          // normal reading keeps its own speed
    }

    // Listen to text changes only while a typing switch is on (saves battery)
    private fun applyEvents() {
        val info = serviceInfo ?: return
        var types = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (prefs.getBoolean("speak_soft_keys", false) || prefs.getBoolean("speak_hard_keys", false))
            types = types or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        if (info.eventTypes != types) { info.eventTypes = types; serviceInfo = info }
    }

    // Says each typed letter, the finished word after a space or punctuation, and a deleted letter
    private fun speakTyping(e: AccessibilityEvent) {
        val hard = System.currentTimeMillis() - lastHardKey < 700L
        if (!prefs.getBoolean(if (hard) "speak_hard_keys" else "speak_soft_keys", false) || !ready) return
        if (e.className?.toString()?.endsWith("EditText") != true && e.source?.isEditable != true) return
        if (e.isPassword) { if (e.addedCount > 0) sayTyped("dot"); return }
        val text = e.text.joinToString("")
        val before = e.beforeText?.toString() ?: ""
        val from = e.fromIndex
        if (from < 0 || e.addedCount < 0 || e.removedCount < 0 ||
            from + e.addedCount > text.length || from + e.removedCount > before.length) return
        val added = text.substring(from, from + e.addedCount)
        val removed = before.substring(from, from + e.removedCount)
        val same = added.commonPrefixWith(removed).length
        val fresh = added.substring(same)
        if (fresh.isEmpty()) {
            val gone = removed.substring(same)
            if (gone.length == 1) sayTyped(if (gone == " ") "space deleted" else "$gone deleted")
        } else if (fresh.all { !it.isLetterOrDigit() }) {
            val word = text.substring(0, from + same).takeLastWhile { !it.isWhitespace() }
            sayTyped(word.ifBlank { if (fresh == " ") "space" else fresh })
        } else sayTyped(fresh)
    }
    override fun onInterrupt() { stopSpeech() }
    override fun onDestroy() {
        try { accessibilityButtonController.unregisterAccessibilityButtonCallback(navCallback) } catch (e: Exception) {}
        if (::btn.isInitialized) wm.removeView(btn)
        if (::overlay.isInitialized) wm.removeView(overlay)
        tts?.shutdown(); super.onDestroy()
    }
}
