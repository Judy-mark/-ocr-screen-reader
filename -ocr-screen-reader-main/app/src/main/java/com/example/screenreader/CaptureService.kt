package com.example.screenreader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.view.WindowManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

// Latest OCR result of the whole screen, shared with the accessibility service
object LiveOcr {
    @Volatile var text: Text? = null
    @Volatile var dirty = true        // true = the screen may have changed since `text` was read
    @Volatile var running = false
}

// Optional "live capture": keeps reading the screen while it changes, so the text is ready before you tap
class CaptureService : Service() {
    private val thread = HandlerThread("live-ocr").also { it.start() }
    private val handler = Handler(thread.looper)
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var held: Image? = null
    private var scheduled = false
    private var lastRun = 0L
    private var lastSig: IntArray? = null
    @Volatile private var busy = false
    @Volatile private var seq = 0

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null || code == 0) { stopSelf(); return START_NOT_STICKY }
        startFg()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)
        projection = mp
        LiveOcr.running = true
        handler.post { build() }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("live", "Live capture", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0,
            Intent(this, CaptureService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "live")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("OCR Screen Reader: live capture is on")
            .setContentText("Tap to turn it off")
            .setContentIntent(stop)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    // (Re)create the capture surface at the current screen size (also after rotation)
    private fun build() {
        val p = projection ?: return
        val b = (getSystemService(Context.WINDOW_SERVICE) as WindowManager).currentWindowMetrics.bounds
        val w = b.width()
        val h = b.height()
        val dpi = resources.displayMetrics.densityDpi
        held?.close()
        held = null
        val old = reader
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ rd -> onFrame(rd) }, handler)
        val d = display
        if (d == null) {
            display = p.createVirtualDisplay("live-ocr", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler)
        } else {
            d.resize(w, h, dpi)
            d.surface = r.surface
        }
        reader = r
        try { old?.close() } catch (e: Exception) {}
        lastSig = null
        LiveOcr.text = null
        LiveOcr.dirty = true
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        if (projection != null) handler.post { build() }
    }

    private fun onFrame(rd: ImageReader) {
        val img: Image? = try { rd.acquireLatestImage() } catch (e: Exception) { null }
        if (img == null) return
        held?.close()
        held = img
        LiveOcr.dirty = true
        seq++
        if (!scheduled) {
            scheduled = true
            val wait = (300L - (System.currentTimeMillis() - lastRun)).coerceAtLeast(0L)
            handler.postDelayed({ scheduled = false; process() }, wait)
        }
    }

    private fun process() {
        val img = held ?: return
        if (busy) { handler.postDelayed({ process() }, 150L); return }
        held = null
        lastRun = System.currentTimeMillis()
        try {
            val w = img.width
            val h = img.height
            val plane = img.planes[0]
            val pad = (plane.rowStride - plane.pixelStride * w) / plane.pixelStride
            var bmp = Bitmap.createBitmap(w + pad, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(plane.buffer)
            if (pad > 0) bmp = Bitmap.createBitmap(bmp, 0, 0, w, h)
            val sig = signature(bmp, w, h)
            val prev = lastSig
            if (prev != null && !changed(prev, sig) && LiveOcr.text != null) {
                LiveOcr.dirty = false          // only tiny changes: the old text is still right
                return
            }
            lastSig = sig
            busy = true
            val my = seq
            ocr.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { t ->
                    LiveOcr.text = t
                    if (my == seq) LiveOcr.dirty = false
                    busy = false
                }
                .addOnFailureListener { busy = false }
        } finally {
            img.close()
        }
    }

    private fun signature(b: Bitmap, w: Int, h: Int): IntArray {
        val out = IntArray(48 * 96)
        var k = 0
        for (yy in 0 until 96) {
            for (xx in 0 until 48) {
                out[k++] = b.getPixel(xx * (w - 1) / 47, yy * (h - 1) / 95)
            }
        }
        return out
    }

    private fun changed(a: IntArray, b: IntArray): Boolean {
        var diff = 0
        for (i in a.indices) {
            val p = a[i]
            val q = b[i]
            val d = Math.abs(((p shr 16) and 0xFF) - ((q shr 16) and 0xFF)) +
                    Math.abs(((p shr 8) and 0xFF) - ((q shr 8) and 0xFF)) +
                    Math.abs((p and 0xFF) - (q and 0xFF))
            if (d > 40) diff++
        }
        return diff > 3
    }

    override fun onDestroy() {
        LiveOcr.running = false
        LiveOcr.text = null
        LiveOcr.dirty = true
        try { display?.release() } catch (e: Exception) {}
        try { reader?.close() } catch (e: Exception) {}
        try { projection?.stop() } catch (e: Exception) {}
        try { held?.close() } catch (e: Exception) {}
        thread.quitSafely()
        super.onDestroy()
    }
}
