package com.example.screenreader

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.SharedPreferences
import android.content.Intent
import android.media.AudioManager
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
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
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
    private val alwaysOn get() = prefs.getBoolean("always_on", false)
    private var selecting = false
    private var quiet = false          // armed but not tinted yet, so the first screenshot is clean
    private var preAt = 0L
    private var wantArea: Rect? = null
    private var selX = 0f
    private var selY = 0f
    private val selectTimeout = Runnable { disarm() }
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        main.post { updateGame(); applyMode(); applyStyle(); if (key == "rate" && p.getInt("rate", 0) == 0) initTts() }
    }

    // ---------------- TTS (follows the system default engine) ----------------
    private var tts: TextToSpeech? = null
    private var engine: String? = null
    private var ready = false
    private var pending: String? = null
    private fun curEngine(): String? = Settings.Secure.getString(contentResolver, "tts_default_synth")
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
                ready = true
                pending?.let { say(it) }; pending = null
            } else toast("TTS error: check your Text-to-speech settings")
        }, engine)
    }
    private fun say(t: String) {
        val k = prefs.getInt("rate", 0)
        if (k > 0) tts?.setSpeechRate(0.4f + 0.1f * k)   // 0 = follow system
        lastSpoke = System.currentTimeMillis()
        tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "sr")
    }
    private var lastSpoke = 0L
    private var lastText = ""
    private var lastAt = 0L
    private fun speak(t: String) {
        // Spamming taps on the same text reads it only once
        val now = System.currentTimeMillis()
        if (t == lastText && (tts?.isSpeaking == true || now - lastAt < 1500L)) return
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
        if (!readImages) refreshCache()
        if (readImages) {
            val live = liveText()
            if (live != null) { preOcr = live; preAt = System.currentTimeMillis(); quiet = false }
            else { quiet = true; if (!ocrBusy) startOcr() }
        }
        applyMode()
        overlay.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
        main.removeCallbacks(selectTimeout)
        main.postDelayed(selectTimeout, 10000L)
    }

    private fun disarm() {
        selecting = false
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
        updateGame()
        applyMode()

        // Navigation-bar accessibility button (same place as Select to Speak)
        accessibilityButtonController.registerAccessibilityButtonCallback(navCallback)
    }

    private var lastNavClick = 0L
    private var lastBtn = 0L
    private val navCallback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
        override fun onClicked(controller: AccessibilityButtonController) {
            if (!prefs.getBoolean("use_nav", true)) return
            val now = System.currentTimeMillis()
            if (!prefs.getBoolean("nav_double", false)) {
                if (now - lastNavClick > 300L) { lastNavClick = now; onTap() }
                return
            }
            if (now - lastNavClick < 500L) {          // double press = read the whole screen (optional)
                lastNavClick = 0L
                if (selecting) disarm()
                tts?.stop()
                readWhole()
            } else {
                lastNavClick = now
                onTap()                               // single press = select to speak / stop reading
            }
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
        if (read) readAt(sx, sy) else tts?.stop()   // reading never waits for the tap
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
        if (tts?.isSpeaking == true) { tts?.stop(); return }
        if (alwaysOn) return                     // always-on: the button only stops reading
        if (selecting) disarm() else arm()
    }

    private fun onLongPress() {
        if (alwaysOn) {
            paused = !paused
            tts?.stop()
            applyMode()
            toast(if (paused) "Paused" else "Tap-to-read resumed")
        } else readWhole()
    }

    private fun readWhole() {
        Thread {
            val m = if (!readImages) allText() else null
            main.post {
                if (m != null) speak(m)
                else if (!readImages) toast("No text found")
                else { btn.visibility = View.INVISIBLE; main.postDelayed({ captureAll() }, 200) }
            }
        }.start()
    }

    // ---------------- reading ----------------
    // 1) the text data apps provide (instant)  2) OCR on a screenshot (games, images)
    private fun readAt(x: Float, y: Float) {
        if (!readImages) {
            val c = freshCache()
            if (c != null) {          // snapshot is ready: answer instantly
                val m = itemAt(c, x.toInt(), y.toInt()) ?: batteryAt(x, y)
                if (m != null) speak(m) else toast("No text found there")
                return
            }
        }
        Thread {
            val m = if (!readImages) (nodeTextAt(x.toInt(), y.toInt()) ?: batteryAt(x, y)) else null
            main.post {
                if (m != null) speak(m)
                else if (!readImages) toast("No text found there")
                else ocrRead(x, y)
            }
        }.start()
    }

    private fun ocrRead(x: Float, y: Float) {
        val t = readyOcr()
        if (t != null) { speakPick(t, x, y); return }
        wantX = x; wantY = y; ocrWant = true
        if (!ocrBusy) startOcr()
    }

    private fun speakPick(t: Text, x: Float, y: Float) {
        val s = pick(t, x, y)
        if (s.isNullOrBlank()) toast("No text found there") else speak(s)
    }

    // Started shortly before the hold time ends, so the result is ready when the hold fires
    private fun prefetch() {
        if (!readImages) { if (freshCache() == null) refreshCache(); return }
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
                    .addOnSuccessListener { t -> if (t.text.isBlank()) toast("No text found") else speak(t.text) }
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
    private class Item(val rect: Rect, val label: String, val win: Int, val group: Group?, val self: Boolean)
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
            fun walk(n: AccessibilityNodeInfo?, depth: Int, grp: Group?) {
                if (n == null || depth > 60 || !n.isVisibleToUser) return
                val r = Rect()
                n.getBoundsInScreen(r)
                if (grp == null && px != null && py != null && !r.isEmpty && !r.contains(px, py)) return
                val t = labelOf(n)
                var g = grp
                var self = false
                if (g == null && depth > 0 && n.isClickable && n.childCount > 0) {
                    g = Group(Rect(r), t.takeIf { it.isNotBlank() })
                    self = true
                }
                if (t.isNotBlank() && !r.isEmpty) items.add(Item(r, t, w, g, self))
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
        val src = list.filter { it.group?.label == null || it.self }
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
        val hit = best ?: return null
        val g = hit.group ?: return hit.label
        g.label?.let { return it }
        val d = resources.displayMetrics
        val big = g.rect.width().toLong() * g.rect.height() > 0.5 * d.widthPixels * d.heightPixels
        val members = items.filter { it.group === g }
        if (big || members.size > 12) return hit.label
        return joinLabels(members).ifBlank { hit.label }
    }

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

    // Name of an item: its text, description or state, or, for an icon with no label, a name made from its id
    private fun labelOf(n: AccessibilityNodeInfo): String {
        val parts = ArrayList<String>()
        n.text?.toString()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        n.contentDescription?.toString()?.takeIf { it.isNotBlank() && !parts.contains(it) }?.let { parts.add(it) }
        if (parts.isEmpty()) n.tooltipText?.toString()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        if (parts.isEmpty()) n.hintText?.toString()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        n.stateDescription?.toString()?.takeIf { it.isNotBlank() && !parts.contains(it) }?.let { parts.add(it) }
        if (parts.isNotEmpty()) return parts.joinToString(", ")
        val cls = n.className?.toString() ?: ""
        val icon = cls.endsWith("ImageView") || cls.endsWith("ImageButton") || cls.endsWith("Button")
        if (n.childCount == 0 && (n.isClickable || icon)) {
            val id = n.viewIdResourceName?.substringAfterLast('/')
                ?.replace(Regex("^(ic|icon|btn|button|img|iv|ib)_"), "")
                ?.replace(Regex("[_\\-]+"), " ")?.trim()
            if (!id.isNullOrBlank()) return id
            if (n.isClickable) return "button"
        }
        return ""
    }

    // Text data from the apps' own accessibility info (what other screen readers use), all windows
    private fun nodeTextAt(x: Int, y: Int): String? =
        itemAt(freshCache() ?: buildItems(x, y), x, y)

    private fun collectText(accept: (Rect) -> Boolean): String? {
        val items = ArrayList<Triple<Int, Int, String>>()
        val r = Rect()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 60 || !n.isVisibleToUser) return
            val t = labelOf(n)
            if (t.isNotBlank()) { n.getBoundsInScreen(r); if (accept(r)) items.add(Triple(r.top, r.left, t)) }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        for (root in roots()) walk(root, 0)
        if (items.isEmpty()) return null
        items.sortWith(compareBy<Triple<Int, Int, String>>({ it.first / 40 }, { it.second }))
        return items.map { it.third }.distinct().joinToString(". ")
    }

    private fun allText(): String? {
        val items = buildItems(null, null)
        if (items.isEmpty()) return null
        return joinLabels(items).ifBlank { null }
    }

    // Read everything inside a dragged area
    private fun readRect(area: Rect) {
        Thread {
            var m: String? = null
            if (!readImages) {
                val items = freshCache() ?: buildItems(null, null)
                m = joinLabels(items.filter { Rect.intersects(it.rect, area) }).ifBlank { null }
                if (m == null) m = itemAt(items, area.centerX(), area.centerY())
            }
            val res = m
            main.post {
                if (res != null) speak(res)
                else if (!readImages) toast("No text found there")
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
        if (lines.isEmpty()) { toast("No text found there"); return }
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

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    // Is the app in front a game? Android's game flag/category, apps you picked, or apps found automatically
    @Suppress("DEPRECATION")
    private fun isGame(pkg: String): Boolean {
        val picked = prefs.getStringSet("game_pkgs", emptySet()) ?: emptySet()
        if (pkg in picked) return true
        if (prefs.getBoolean("auto_detect", true) && pkg in (prefs.getStringSet("auto_found", emptySet()) ?: emptySet())) return true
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
        main.postDelayed({
            Thread {
                var count = 0
                try {
                    for (w in windows) {
                        if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                        val r = w.root ?: continue
                        if (r.packageName?.toString() != pkg) continue
                        fun walk(n: AccessibilityNodeInfo?, d: Int) {
                            if (n == null || d > 40 || count >= 4) return
                            if (n.isVisibleToUser && labelOf(n).isNotBlank()) count++
                            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
                        }
                        walk(r, 0)
                        break
                    }
                } catch (e: Exception) { return@Thread }
                if (count <= 1) {
                    val set = HashSet(prefs.getStringSet("auto_found", emptySet()) ?: emptySet())
                    if (set.add(pkg)) prefs.edit().putStringSet("auto_found", set).apply()
                    main.post { updateGame() }
                }
            }.start()
        }, 2500L)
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
        if (pkg != null && !g) scheduleDetect(pkg)
        if (pkg == null || g) checkedPkg = if (g) pkg else null
    }

    // While it is speaking, the volume keys change the speech (accessibility) volume
    override fun onKeyEvent(e: KeyEvent): Boolean {
        val k = e.keyCode
        if ((k != KeyEvent.KEYCODE_VOLUME_UP && k != KeyEvent.KEYCODE_VOLUME_DOWN) || !prefs.getBoolean("vol_keys", true)) return false
        val active = tts?.isSpeaking == true || System.currentTimeMillis() - lastSpoke < 5000L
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
    }
    override fun onInterrupt() { tts?.stop() }
    override fun onDestroy() {
        try { accessibilityButtonController.unregisterAccessibilityButtonCallback(navCallback) } catch (e: Exception) {}
        if (::btn.isInitialized) wm.removeView(btn)
        if (::overlay.isInitialized) wm.removeView(overlay)
        tts?.shutdown(); super.onDestroy()
    }
}
