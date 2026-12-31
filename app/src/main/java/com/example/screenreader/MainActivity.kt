package com.example.screenreader

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private var gaming = true
    private var bg = 0
    private var cardBg = 0
    private var accent = 0
    private var edge = 0
    private var tx = 0
    private var sub = 0
    private var step = -1                 // -1 = settings screen, 0..4 = intro steps
    private var statusView: TextView? = null
    private var mainSwitch: Switch? = null
    private val lastStep = 4
    private val good = 0xFF00E676.toInt()
    private val bad = 0xFFFF5252.toInt()
    private val fixedKeySha = "e7946c97fed90cbbb16200aee0646c9b9996e76bc75f75e7621a764aa913138d"
    private val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
    private val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = getSharedPreferences("sr", Context.MODE_PRIVATE)
        gaming = if (prefs.getBoolean("theme_system", false))
            resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        else prefs.getBoolean("dark", true)
        if (gaming) {
            bg = 0xFF0A0A10.toInt(); cardBg = 0xFF16161F.toInt(); accent = 0xFFE5173F.toInt()
            edge = 0xFF5A0F1E.toInt(); tx = 0xFFF4F4F8.toInt(); sub = 0xFF9C9CB0.toInt()
        } else {
            bg = 0xFFF6F6F8.toInt(); cardBg = 0xFFFFFFFF.toInt(); accent = 0xFFD50F2F.toInt()
            edge = 0xFFE0E0E6.toInt(); tx = 0xFF111118.toInt(); sub = 0xFF55556A.toInt()
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
        window.statusBarColor = bg
        window.navigationBarColor = bg
        if (prefs.getBoolean("onboarded", false)) {
            showSettings()
            maybeShowWhatsNew()
            autoCheck()
        } else showStep(0)
    }

    override fun onResume() {
        super.onResume()
        if (step >= 0) showStep(step) else { statusView?.let { refreshStatus(it) }; mainSwitch?.isChecked = serviceOn() }
    }

    // ---------- helpers ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun serviceOn(): Boolean {
        val c = ComponentName(this, ReaderService::class.java)
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return s.split(':').any { it.equals(c.flattenToString(), true) || it.equals(c.flattenToShortString(), true) }
    }
    private fun keyIsPermanent(): Boolean {
        return try {
            val pi = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val sig = pi.signingInfo?.apkContentsSigners?.firstOrNull()
            if (sig == null) false
            else MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) } == fixedKeySha
        } catch (e: Exception) { false }
    }

    private fun refreshStatus(tv: TextView) {
        val on = serviceOn()
        tv.text = if (on) "Accessibility service: ✅ Enabled" else "Accessibility service: ❌ Not enabled yet"
        tv.setTextColor(if (on) good else bad)
    }

    private fun rounded(color: Int, stroke: Int, radius: Int, sw: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat(); setStroke(dp(sw), stroke)
    }

    private fun text(t: String, size: Float = 16f, bold: Boolean = false, color: Int = tx) = TextView(this).apply {
        text = t; setTextColor(color); textSize = size; setPadding(0, dp(10), 0, 0)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun title(t: String) = text(t.uppercase(), 24f, true, accent).apply { letterSpacing = 0.06f }

    private fun button(t: String, f: () -> Unit) = Button(this).apply {
        text = t; setTextColor(0xFFFFFFFF.toInt()); textSize = 14f; setTypeface(typeface, Typeface.BOLD)
        val n = rounded(accent, 0xFFFF6B81.toInt(), 14, 2)
        val p = rounded(0xFF9E0F2A.toInt(), 0xFFFF6B81.toInt(), 14, 2)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), p)
            addState(intArrayOf(), n)
        }
        setOnClickListener { f() }
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) }
    }

    private fun newCard(root: LinearLayout): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardBg, edge, 14, 1)
            setPadding(dp(16), dp(6), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(14) }
        }
        root.addView(c)
        return c
    }

    private fun header(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(ImageView(this@MainActivity).apply {
            setImageResource(R.drawable.logo)
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        })
        addView(TextView(this@MainActivity).apply {
            text = "OCR SCREEN READER"; setTextColor(tx); textSize = 20f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.06f; setPadding(dp(14), 0, 0, 0)
        })
    }

    private fun page(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(40), dp(20), dp(32))
    }
    private fun screen(root: LinearLayout) = setContentView(ScrollView(this).apply { setBackgroundColor(bg); addView(root) })

    private fun openAccessibility() = startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    private fun pickGames() {
        val pm = packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { Pair(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
            .distinctBy { it.first }.filter { it.first != packageName }.sortedBy { it.second.lowercase() }
        val picked = (prefs.getStringSet("game_pkgs", emptySet()) ?: emptySet()).toMutableSet()
        val checked = BooleanArray(apps.size) { apps[it].first in picked }
        dialogBuilder().setTitle("Game apps")
            .setMultiChoiceItems(apps.map { it.second }.toTypedArray(), checked) { _, i, on ->
                if (on) picked.add(apps[i].first) else picked.remove(apps[i].first)
            }
            .setPositiveButton("Save") { _, _ -> prefs.edit().putStringSet("game_pkgs", picked).apply() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun openAutostart() {
        val tries = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")))
        for (i in tries) { try { startActivity(i); return } catch (e: Exception) {} }
        openAppInfo()
    }
    private fun openBattery() {
        try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (e: Exception) { openAppInfo() }
    }
    private fun openAppInfo() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    private fun openTts() {
        try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
        catch (e: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    // ---------- intro ----------
    private fun body(root: LinearLayout, t: String, size: Float = 16f) {
        newCard(root).addView(text(t, size))
    }

    private fun showStep(i: Int) {
        step = i
        statusView = null
        mainSwitch = null
        val root = page()
        if (i == 0) {
            root.addView(ImageView(this).apply {
                setImageResource(R.drawable.logo)
                layoutParams = LinearLayout.LayoutParams(dp(120), dp(120)).apply { gravity = Gravity.CENTER_HORIZONTAL }
            })
        }
        root.addView(text("STEP ${i + 1} OF ${lastStep + 1}", 12f, true, sub))
        when (i) {
            0 -> {
                root.addView(title("Welcome to OCR Screen Reader!"))
                body(root, "OCR Screen Reader reads text aloud from anywhere on your Android screen, even in games and images that other screen readers skip.\n\nIt finds the text using on-device Optical Character Recognition (OCR) and speaks it with your phone's own Text-to-speech voice. The app uses the internet only to check for new versions. What is on your screen never leaves your phone.\n\nNote: some apps (such as banking apps and a few games) block screenshots, so nothing can be read there. Requires Android 11 or newer.")
            }
            1 -> {
                root.addView(title("How It Works"))
                body(root, "• Select to speak: tap the small speaker button, then tap the text you want to hear, or drag over an area. Only that text is read. Nothing watches your touches until you tap the button, so your game is not slowed down.\n\n• Whole screen: long press the speaker button to read everything on the screen.\n\n• Stop: tap the button while it is reading.\n\n• You can drag the button anywhere. Its size and opacity can be changed in settings.\n\n• Advanced (in settings): always-on hold to read, where you rest a finger on text to read it, and keep holding longer for a real long press in the app.")
            }
            2 -> {
                root.addView(title("Accessibility Permission"))
                body(root, "OCR Screen Reader needs the Accessibility Service permission. It uses it only to:\n\n• take a screenshot when you hold your finger on the screen,\n• read the on-screen text data your apps provide (the same information screen readers use),\n• recognize the text in a screenshot when no text data is available, and\n• pass your taps and swipes through to the app underneath.\n\nScreenshots are processed on your phone, never saved or sent anywhere, and no personal data is collected. You can turn the service off any time in Android settings.")
                val st = text("", 17f, true)
                refreshStatus(st)
                newCard(root).addView(st)
                root.addView(button("Open Accessibility settings") { openAccessibility() })
                body(root, "Find “OCR Screen Reader” in the list, turn it on, and tap Allow.\n\nIf the switch is greyed out or Android says “Restricted setting”, open App info, tap ⋮ (top right), choose “Allow restricted settings”, then try again.", 14f)
                root.addView(button("Open App info") { openAppInfo() })
            }
            3 -> {
                root.addView(title("Voice and Speech Settings"))
                body(root, "OCR Screen Reader uses your phone's default Text-to-speech engine to speak the recognized text. Change the engine, voice and language in Android's Text-to-speech settings and the app follows them. You can also adjust speech speed in this app's settings.")
                root.addView(button("Text-to-speech settings") { openTts() })
            }
            else -> {
                root.addView(title("You're All Set!"))
                body(root, "Tap Finish to complete the introduction. Then open your game or app, tap the speaker button, and tap or drag over the text you want to hear.\n\nYou can change the button size, opacity, hold time, speech speed and theme on the next screen, and replay this intro anytime with “Show intro again”.\n\nThank you for choosing OCR Screen Reader!")
                val st = text("", 15f, true)
                refreshStatus(st)
                root.addView(st)
            }
        }
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(16), 0, 0) }
        val w = LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = dp(8) }
        if (i > 0) nav.addView(button("Back") { showStep(i - 1) }, w)
        nav.addView(button(if (i == lastStep) "Finish" else "Next") {
            if (i == lastStep) finishIntro(true) else showStep(i + 1)
        }, w)
        root.addView(nav)
        if (i < lastStep) root.addView(button("Skip intro") { finishIntro(false) })
        screen(root)
    }

    private fun finishIntro(enableReading: Boolean) {
        val e = prefs.edit().putBoolean("onboarded", true).putInt("seen_code", localCode())
        e.apply()
        showSettings()
    }

    // ---------- settings ----------
    private fun toggle(root: LinearLayout, t: String, key: String, def: Boolean, desc: String = "", onChange: ((Boolean) -> Unit)? = null) {
        val c = newCard(root)
        c.addView(Switch(this).apply {
            text = t; setTextColor(tx); textSize = 17f; setPadding(0, dp(10), 0, dp(4))
            isChecked = prefs.getBoolean(key, def)
            val on = intArrayOf(android.R.attr.state_checked)
            thumbTintList = ColorStateList(arrayOf(on, intArrayOf()), intArrayOf(accent, 0xFF8A8A9A.toInt()))
            trackTintList = ColorStateList(arrayOf(on, intArrayOf()), intArrayOf((accent and 0xFFFFFF) or 0x66000000, 0x55888899))
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean(key, v).apply()
                if (key == "dark" || key == "theme_system") recreate()
                onChange?.invoke(v)
            }
        })
        if (desc.isNotEmpty()) c.addView(text(desc, 13f, false, sub))
    }

    private fun slider(root: LinearLayout, t: String, key: String, lo: Int, hi: Int, def: Int, fmt: (Int) -> String) {
        val c = newCard(root)
        val v0 = prefs.getInt(key, def)
        val tv = text("$t: ${fmt(v0)}", 15f, true)
        val sb = SeekBar(this).apply {
            max = hi; min = lo; progress = v0
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                    tv.text = "$t: ${fmt(p)}"
                    if (u) prefs.edit().putInt(key, p).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        c.addView(tv); c.addView(sb)
    }

    // ---------- built-in voice ----------
    private fun downloadVoice(voice: String, b: Button, bar: ProgressBar, done: () -> Unit) {
        b.isEnabled = false
        Thread {
            val dir = SherpaVoice.dir(this, voice).apply { mkdirs() }
            fun open(url: String): java.io.InputStream {
                val con = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                con.connectTimeout = 15000; con.readTimeout = 30000
                if (con.responseCode != 200) throw java.io.IOException("server said ${con.responseCode}")
                val total = con.contentLengthLong
                return object : java.io.FilterInputStream(con.inputStream) {
                    var got = 0L
                    var shown = -1L
                    fun count(n: Int): Int {
                        if (n > 0 && total > 0) {
                            got += n
                            val pct = got * 100 / total
                            if (pct != shown) {
                                shown = pct
                                runOnUiThread { bar.visibility = View.VISIBLE; bar.progress = pct.toInt(); b.text = "Downloading… $pct%" }
                            }
                        }
                        return n
                    }
                    override fun read(): Int { val c = super.read(); if (c >= 0) count(1); return c }
                    override fun read(buf: ByteArray, off: Int, len: Int): Int = count(super.read(buf, off, len))
                }
            }
            // writes to a temporary file first, so a broken download is never used
            fun save(input: java.io.InputStream, file: java.io.File) {
                file.parentFile?.mkdirs()
                val part = java.io.File(file.path + ".part")
                part.outputStream().use { input.copyTo(it, 65536) }
                part.renameTo(file)
            }
            val error = try {
                runOnUiThread { b.text = "Downloading, please wait…" }
                if (voice == "tgl") {
                    val base = "https://huggingface.co/willwade/mms-tts-multilingual-models-onnx/resolve/main/tgl/"
                    for (name in listOf("tokens.txt", "model.onnx"))
                        open(base + name).use { save(it, java.io.File(dir, name)) }
                } else {
                    val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-${SherpaVoice.piper(voice)}.tar.bz2"
                    open(url).use { raw ->
                        val tar = TarArchiveInputStream(BZip2CompressorInputStream(raw.buffered()))
                        while (true) {
                            val entry = tar.nextTarEntry ?: break
                            val file = java.io.File(dir, entry.name.substringAfter('/'))
                            if (entry.isDirectory || !file.canonicalPath.startsWith(dir.canonicalPath + "/")) continue
                            save(tar, file)
                        }
                    }
                    java.io.File(dir, "ready").writeText("ok")
                }
                null
            } catch (e: Exception) { e.message ?: "error" }
            runOnUiThread {
                b.isEnabled = true
                bar.visibility = View.GONE
                if (error == null) done() else b.text = "Failed ($error). Tap to retry"
            }
        }.start()
    }

    // ---------- tabs ----------
    private var curTab = 0

    // Marks that the cards added after this belong to tab n
    private fun tab(root: LinearLayout, n: Int) = root.addView(View(this).apply { tag = n })

    private fun tabbed(root: LinearLayout) {
        val names = listOf("Home", "Reading", "Button", "TTS", "More")
        val pages = names.map { page().apply { setPadding(dp(16), 0, dp(16), dp(24)) } }
        val head = page().apply { setPadding(dp(16), dp(12), dp(16), dp(8)) }
        val children = (0 until root.childCount).map { root.getChildAt(it) }
        root.removeAllViews()
        head.addView(children.first())                    // the app header stays on top
        var n = 0
        for (v in children.drop(1)) {
            val t = v.tag
            if (t is Int) n = t else pages[n].addView(v)
        }
        val scroll = ScrollView(this)
        val bar = LinearLayout(this)
        val labels = names.map { text(it, 14f, true).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(10)) } }
        fun show(i: Int) {
            curTab = i
            scroll.removeAllViews(); scroll.addView(pages[i]); scroll.scrollTo(0, 0)
            labels.forEachIndexed { k, l ->
                l.setTextColor(if (k == i) 0xFFFFFFFF.toInt() else sub)
                l.background = rounded(if (k == i) accent else cardBg, edge, 20, 1)
            }
        }
        labels.forEachIndexed { i, l ->
            bar.addView(l, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
            l.setOnClickListener { show(i) }
        }
        head.addView(bar)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg)
            addView(head)
            addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        })
        show(curTab)
    }

    private fun showSettings() {
        step = -1
        val root = page()
        root.addView(header())
        // Main on/off switch, like other accessibility apps. Android only lets the user change it in Accessibility settings.
        val mc = newCard(root)
        val sw = Switch(this).apply {
            text = "Use OCR Screen Reader"; setTextColor(tx); textSize = 18f; setPadding(0, dp(10), 0, dp(4))
            isChecked = serviceOn()
            val on = intArrayOf(android.R.attr.state_checked)
            thumbTintList = ColorStateList(arrayOf(on, intArrayOf()), intArrayOf(accent, 0xFF8A8A9A.toInt()))
            trackTintList = ColorStateList(arrayOf(on, intArrayOf()), intArrayOf((accent and 0xFFFFFF) or 0x66000000, 0x55888899))
            setOnClickListener { isChecked = serviceOn(); openAccessibility() }
        }
        mainSwitch = sw
        mc.addView(sw)
        mc.addView(text("Tap to turn the service on or off in Android Accessibility settings. If it says “This service is malfunctioning” there, turn it off and on again.", 13f, false, sub))
        val c = newCard(root)
        val st = text("", 16f, true)
        refreshStatus(st)
        statusView = st
        c.addView(st)
        val eng = Settings.Secure.getString(contentResolver, "tts_default_synth") ?: "default"
        c.addView(text("Text-to-speech engine in use: $eng", 13f, false, sub))
        c.addView(text(if (keyIsPermanent()) "Updates: ✅ permanent key (new versions install over this one)" else "Updates: ⚠️ temporary key (the next update needs an uninstall first)", 13f, false, sub))
        c.addView(text("Version ${versionLabel()}", 13f, false, sub))
        if (prefs.getBoolean("live_capture", false) && !LiveOcr.running) c.addView(text("Live capture is not running. Turn it off and on again in the settings below.", 13f, false, bad))
        if (!serviceOn()) c.addView(text("The service is off. Android switches it off after some updates. Tap “Enable OCR Screen Reader in Accessibility” below and turn it on again.", 13f, false, bad))
        root.addView(button("Enable OCR Screen Reader in Accessibility") { openAccessibility() })
        root.addView(button("Text-to-speech settings (engine/voice)") { openTts() })
        newCard(root).apply {
            addView(text("Keep it running", 17f, true, accent))
            addView(text("Some phones (Xiaomi, Oppo, Vivo, Samsung) stop the service when you close the app from recent apps, then Android shows “malfunctioning”. To prevent that:\n• Allow Autostart for this app.\n• Set Battery saver to “No restrictions”.\n• Lock the app in recent apps (pull down or long press its card, then tap the lock).", 14f))
        }
        root.addView(button("Autostart / background settings") { openAutostart() })
        root.addView(button("Battery settings") { openBattery() })
        newCard(root).apply {
            addView(text("Select to speak", 17f, true, accent))
            addView(text("1. Tap the orange speaker button 🔊 (you can drag it anywhere; it shows by itself in games), or tap the accessibility button in the navigation bar.\n2. Tap the text you want to hear, or drag over an area. Everything the area touches is read.\n3. Long press the floating button to read the whole screen (the navigation bar double-press is optional in settings).\n\nNothing watches your touches until you tap the button, so your game stays fast.", 14f))
        }
        tab(root, 2)
        toggle(root, "Key test", "key_test", false,
            "Shows every key the app receives. Use only for checking, then turn off.")
        toggle(root, "Keyboard shortcuts", "kb_keys", true,
            "Ctrl = navigation bar button, Ctrl+Alt+Space = cursor, Ctrl+Alt+F = mouse reading.")
        toggle(root, "Use accessibility button (navigation bar)", "use_nav", true,
            "Start Select to speak from the accessibility button in the navigation bar. Press once to select, press twice quickly to read the whole screen. Turn this off if you only use the floating button.")
        tab(root, 1)
        run {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val mx = am.getStreamMaxVolume(AudioManager.STREAM_ACCESSIBILITY)
            val vc = newCard(root)
            val tv = text("Speech volume (accessibility): ${am.getStreamVolume(AudioManager.STREAM_ACCESSIBILITY)} / $mx", 15f, true)
            val sb = SeekBar(this).apply {
                max = mx; progress = am.getStreamVolume(AudioManager.STREAM_ACCESSIBILITY)
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(accent)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                        if (u) am.setStreamVolume(AudioManager.STREAM_ACCESSIBILITY, p, 0)
                        tv.text = "Speech volume (accessibility): $p / $mx"
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            vc.addView(tv); vc.addView(sb)
            vc.addView(text("This is the volume of the voice. It is separate from media volume.", 13f, false, sub))
        }
        toggle(root, "Volume keys change speech volume", "vol_keys", true,
            "While the voice is speaking (and for a few seconds after), the phone's volume keys change the speech volume. At other times they work normally.")
        toggle(root, "Auto-detect games", "auto_detect", true,
            "Apps that draw their own screen and give almost no text data (most games) are found automatically a moment after they open. They then get the blue button and OCR, like the games you choose below.")
        root.addView(button("Forget auto-detected games") { prefs.edit().remove("auto_found2").apply(); toast("Cleared") })
        toggle(root, "Turn on OCR automatically in games", "auto_ocr_games", true,
            "When a game is in front, Read images (OCR) is used automatically, because games usually give no text data. In other apps it follows the “Read images (OCR)” switch.")
        tab(root, 2)
        toggle(root, "Double-press reads the whole screen", "nav_double", false,
            "Off by default so an accidental double press does nothing extra. On: pressing the navigation bar button twice quickly reads everything on the screen.")
        toggle(root, "Show floating button automatically in games", "auto_games", true,
            "The floating button appears by itself (blue while OCR is on) when a game is in front, and hides in other apps (unless “Show floating button” below is on). Games are found by Android's game category plus the apps you choose here.")
        root.addView(button("Choose game apps") { pickGames() })
        toggle(root, "Show floating button", "show_float", false,
            "Turn this off to use only the accessibility button in the navigation bar, like Select to Speak. To set it up: Android Settings > Accessibility > OCR Screen Reader > Shortcut / Accessibility button. With gesture navigation, Android shows a small floating accessibility button instead.")
        tab(root, 1)
        toggle(root, "Live capture (faster, uses more battery)", "live_capture", false,
            "Keeps reading the screen in the background so the text is ready when you tap. Android asks for screen-capture permission and shows a notification while it is on. Off by default.") { on ->
            if (on) {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mpm.createScreenCaptureIntent(), 77)
            } else stopService(Intent(this, CaptureService::class.java))
        }
        toggle(root, "Read the whole row", "whole_row", false,
            "Off: reads only the text you tap, for example just the comment. On: reads everything in the row, such as the name, message and time.")
        toggle(root, "Speak typing: on-screen keyboard", "speak_soft_keys", false,
            "Says each letter you type, then the word after a space. Passwords are read as “dot”.")
        toggle(root, "Speak typing: physical keyboard", "speak_hard_keys", false,
            "The same, for a USB or Bluetooth keyboard.")
        toggle(root, "Read images (OCR)", "read_images", false,
            "Off: reads only the text data that apps provide to screen readers, like Select to Speak does. It starts instantly, but games and images have no text to read. On: still uses the app's text first, and reads by OCR on a screenshot where there is none, so text in games and images can be read.")
        slider(root, "Small slide still counts as a tap", "slide_tol", 8, 80, 24) { "$it dp" }
        root.addView(text("A slide shorter than this is treated as a tap, so it still reads. Longer slides select a dragged area.", 13f, false, sub))
        tab(root, 2)
        slider(root, "Button opacity", "opacity", 20, 100, 90) { "$it%" }
        slider(root, "Button size", "size", 30, 90, 44) { "$it dp" }
        toggle(root, "Gamepad controls", "gamepad", false,
            "Hold Select, then press X for the cursor, Y to read the whole screen, B to stop. Left stick moves the cursor, A reads.")
        slider(root, "Cursor speed (gamepad and keyboard)", "stick_speed", 1, 30, 10) { "$it" }
        tab(root, 1)
        slider(root, "Text search distance from touch", "radius", 40, 300, 120) { "$it px" }
        tab(root, 3)
        toggle(root, "Filipino voice (Google)", "google_fil", false,
            "Reads with Google's Filipino voice, whatever the phone's preferred engine is. Needs Speech Services by Google with Filipino downloaded. Overrides the built-in voice.")
        slider(root, "Speech speed", "rate", 0, 16, 0) { if (it == 0) "follow system" else "%.1fx".format(0.4 + 0.1 * it) }
        toggle(root, "Use built-in voice (test)", "builtin_tts", false,
            "Uses the app's own offline voice after you download one below. The Tagalog voice may skip numbers and read English badly. Typing still uses the phone's voice. The Tagalog model is for non-commercial use only.")
        newCard(root).apply {
            addView(text("Built-in voices", 15f, true))
            val now = text("", 13f, false, sub)
            fun refresh() {
                val id = SherpaVoice.current(this@MainActivity)
                val name = SherpaVoice.VOICES.firstOrNull { it[0] == id }?.get(1) ?: id
                now.text = if (SherpaVoice.isDownloaded(this@MainActivity, id)) "Current: $name" else "No voice downloaded yet"
            }
            val bar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal)
                .apply { max = 100; visibility = View.GONE }
            lateinit var b: Button
            b = button("Choose language and voice") {
                val items = SherpaVoice.VOICES.map {
                    if (SherpaVoice.isDownloaded(this@MainActivity, it[0])) "✓ ${it[1]}" else "${it[1]}  •  ${it[2]} MB"
                }.toTypedArray()
                AlertDialog.Builder(this@MainActivity).setTitle("Tap to download or use")
                    .setItems(items) { _, i ->
                        val id = SherpaVoice.VOICES[i][0]
                        val use = { prefs.edit().putString("builtin_voice", id).apply(); b.text = "Choose language and voice"; refresh() }
                        if (SherpaVoice.isDownloaded(this@MainActivity, id)) use() else downloadVoice(id, b, bar, use)
                    }.show()
            }
            addView(now); addView(b); addView(bar)
            refresh()
        }
        tab(root, 4)
        toggle(root, "Follow device theme", "theme_system", false, "Dark or light, the same as the phone. Overrides the switch below.")
        toggle(root, "Gaming theme (dark)", "dark", true, "Off = light theme.")
        toggle(root, "Check for updates automatically", "auto_update", true,
            "When you open the app, it checks once in a while for a new version and shows what is new. Only the version number is requested.")
        root.addView(button("Check for updates") { checkUpdate(true) })
        root.addView(button("What's new") { showWhatsNew() })
        root.addView(button("Show intro again") { showStep(0) })
        tabbed(root)
    }

    // ---------- updates ----------
    private val repo = "Judy-mark/-ocr-screen-reader"
    private var dlReceiver: BroadcastReceiver? = null

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
    private fun localCode(): Int = packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()
    private fun versionLabel(): String {
        val pi = packageManager.getPackageInfo(packageName, 0)
        return "${pi.versionName} (build ${pi.longVersionCode - 100})"
    }
    private fun notes(): String = try {
        resources.openRawResource(R.raw.whats_new).bufferedReader().use { it.readText() }
    } catch (e: Exception) { "" }

    private fun dialogBuilder() = AlertDialog.Builder(this,
        if (gaming) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert)

    private fun bigText(t: String): View = ScrollView(this).apply {
        addView(TextView(this@MainActivity).apply {
            text = t; textSize = 17f; setPadding(dp(20), dp(12), dp(20), dp(12))
            setTextColor(if (gaming) 0xFFF4F4F8.toInt() else 0xFF111118.toInt())
        })
    }

    private fun showWhatsNew() {
        if (isFinishing || isDestroyed) return
        dialogBuilder().setTitle("What's new").setView(bigText(notes())).setPositiveButton("OK", null).show()
    }

    private fun maybeShowWhatsNew() {
        val code = localCode()
        if (prefs.getInt("seen_code", 0) != code) {
            prefs.edit().putInt("seen_code", code).apply()
            showWhatsNew()
        }
    }

    private fun autoCheck() {
        val now = System.currentTimeMillis()
        if (prefs.getBoolean("auto_update", true) && now - prefs.getLong("last_check", 0L) > 6 * 3600 * 1000L) {
            prefs.edit().putLong("last_check", now).apply()
            checkUpdate(false)
        }
    }

    private fun checkUpdate(manual: Boolean) {
        if (manual) toast("Checking for updates…")
        Thread {
            try {
                val c = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                if (c.responseCode != 200) throw Exception("HTTP ${c.responseCode}")
                val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val n = j.getString("tag_name").substringAfterLast('-').toIntOrNull() ?: throw Exception("bad tag")
                val remote = n + 100
                val body = j.optString("body", "")
                var url: String? = null
                val assets = j.getJSONArray("assets")
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.getString("name").endsWith(".apk")) url = a.getString("browser_download_url")
                }
                val local = localCode()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val u = url
                    if (remote > local && u != null) showUpdate("New version: build $n (you have build ${local - 100})", body, u)
                    else if (manual) toast("You have the latest version.")
                }
            } catch (e: Exception) {
                val why = when {
                    (e.message ?: "").startsWith("HTTP 404") -> "No release found for $repo. Check the repository name, and that a build has published a release."
                    (e.message ?: "").startsWith("HTTP") -> "GitHub answered ${e.message} for $repo."
                    else -> "Could not reach GitHub (${e.javaClass.simpleName}). Check your internet."
                }
                runOnUiThread { if (manual) toast("Could not check for updates. $why") }
            }
        }.start()
    }

    private fun showUpdate(label: String, body: String, url: String) {
        dialogBuilder()
            .setTitle("Update available")
            .setView(bigText("$label\n\nWhat's new:\n$body\n\nTap Update now. When Android asks, allow installs from OCR Screen Reader, then tap Install."))
            .setPositiveButton("Update now") { _, _ -> download(url) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun download(url: String) {
        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle("OCR Screen Reader update")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, "update.apk")
        val id = dm.enqueue(req)
        toast("Downloading the update…")
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) != id) return
                try { unregisterReceiver(this) } catch (e: Exception) {}
                dlReceiver = null
                val uri = dm.getUriForDownloadedFile(id)
                if (uri == null) { toast("Download failed. Please try again."); return }
                startActivity(Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        dlReceiver = r
        val f = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_EXPORTED) else registerReceiver(r, f)
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 77) {
            if (res == RESULT_OK && data != null) {
                startForegroundService(Intent(this, CaptureService::class.java).putExtra("code", res).putExtra("data", data))
            } else {
                prefs.edit().putBoolean("live_capture", false).apply()
                toast("Live capture was not allowed.")
                showSettings()
            }
        }
    }

    override fun onDestroy() {
        try { dlReceiver?.let { unregisterReceiver(it) } } catch (e: Exception) {}
        super.onDestroy()
    }
}
