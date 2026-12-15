package com.mangatrans

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.*
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private data class Item(val box: Rect, val text: String)

@Suppress("DEPRECATION")
class TranslatorService : Service() {
    companion object {
        const val ACTION_START = "mt.start"
        const val ACTION_STOP = "mt.stop"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val GW = 48
        private const val GH = 96
    }

    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var recognizer: TextRecognizer? = null
    private var button: TextView? = null
    private var buttonLp: WindowManager.LayoutParams? = null
    private var layer: FrameLayout? = null
    private var job: Job? = null
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    @Volatile private var enabled = true
    private var screenW = 0
    private var screenH = 0
    private var lastFrame: Bitmap? = null
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action != ACTION_START) return START_NOT_STICKY
        if (running) teardown()

        val n = buildNotif()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else intent.getParcelableExtra(EXTRA_DATA)
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val prefs = getSharedPreferences("mt", Context.MODE_PRIVATE)
        recognizer = if (prefs.getString("lang", "ja") == "ja")
            TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels; screenH = dm.heightPixels

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(code, data)
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)
        reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        vDisplay = projection!!.createVirtualDisplay(
            "mt", screenW, screenH, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, null)

        enabled = true
        running = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        main.post { addViews() }
        job = scope.launch { loop() }
        return START_NOT_STICKY
    }

    private fun buildNotif(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("mt", "Manga Translator", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0,
            Intent(this, TranslatorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "mt")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Manga Translator aktif")
            .setContentText("Tap tombol T buat ON/OFF")
            .addAction(Notification.Action.Builder(0, "Stop", stop).build())
            .build()
    }

    // ---------- Overlay ----------
    private fun addViews() {
        val l = FrameLayout(this)
        val lp = WindowManager.LayoutParams(
            screenW, screenH, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28)
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        wm.addView(l, lp)
        layer = l

        val size = (48 * resources.displayMetrics.density).toInt()
        val b = TextView(this).apply {
            text = "T"; setTextColor(Color.WHITE); textSize = 18f
            gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
        }
        val blp = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        blp.gravity = Gravity.TOP or Gravity.START
        blp.x = screenW - size - 20; blp.y = screenH / 3
        b.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { sx = blp.x; sy = blp.y; tx = e.rawX; ty = e.rawY; moved = false }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - tx; val dy = e.rawY - ty
                        if (abs(dx) > 12 || abs(dy) > 12) moved = true
                        if (moved) { blp.x = sx + dx.toInt(); blp.y = sy + dy.toInt(); wm.updateViewLayout(v, blp) }
                    }
                    MotionEvent.ACTION_UP -> if (!moved) toggle()
                }
                return true
            }
        })
        wm.addView(b, blp)
        button = b; buttonLp = blp
        setState(1)
    }

    /** 0 = OFF (abu), 1 = ON (hijau), 2 = lagi kerja (oranye) */
    private fun setState(s: Int) = main.post {
        val color = when (s) { 0 -> 0xFF757575; 2 -> 0xFFEF6C00; else -> 0xFF2E7D32 }.toInt()
        button?.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
    }

    private fun toggle() {
        enabled = !enabled
        if (!enabled) clearOverlay()
        setState(if (enabled) 1 else 0)
    }

    private fun clearOverlay() { main.post { layer?.removeAllViews() } }

    private fun toast(s: String) = main.post { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    private fun showOverlay(items: List<Item>) = main.post {
        val l = layer ?: return@post
        l.removeAllViews()
        val d = resources.displayMetrics.density
        for (it in items) {
            val r = it.box
            var w = r.width() + (16 * d).toInt()
            var h = r.height() + (10 * d).toInt()
            // teks vertikal (sempit & tinggi): lebarin biar teks Indo muat
            if (w * 1.2 < h) w = maxOf(w, (h * 0.8).toInt()).coerceAtMost((screenW * 0.6).toInt())
            w = w.coerceAtMost(screenW); h = h.coerceAtMost(screenH)
            val left = (r.centerX() - w / 2).coerceIn(0, screenW - w)
            val top = (r.centerY() - h / 2).coerceIn(0, screenH - h)
            val tv = TextView(this).apply {
                text = it.text
                setTextColor(Color.BLACK)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply { setColor(0xF5FFFFFF.toInt()); cornerRadius = 12f }
                setPadding(6, 3, 6, 3)
                setAutoSizeTextTypeUniformWithConfiguration(7, 18, 1, TypedValue.COMPLEX_UNIT_SP)
            }
            l.addView(tv, FrameLayout.LayoutParams(w, h).apply {
                gravity = Gravity.TOP or Gravity.START; leftMargin = left; topMargin = top
            })
        }
    }

    // ---------- Capture ----------
    private fun grab(): Bitmap? {
        val img = reader?.acquireLatestImage()
        if (img == null) return lastFrame // layar statis = gak ada frame baru, pakai yang terakhir
        try {
            val p = img.planes[0]
            val bw = p.rowStride / p.pixelStride
            val bmp = Bitmap.createBitmap(bw, img.height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(p.buffer)
            val out = if (bw == img.width) bmp else Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
            lastFrame = out
            return out
        } finally { img.close() }
    }

    private fun thumb(b: Bitmap): IntArray {
        val s = Bitmap.createScaledBitmap(b, GW, GH, true)
        val px = IntArray(GW * GH)
        s.getPixels(px, 0, GW, 0, 0, GW, GH)
        return IntArray(px.size) { i ->
            val c = px[i]; (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
        }
    }

    private fun changed(a: IntArray, b: IntArray): Boolean {
        var n = 0
        for (i in a.indices) if (abs(a[i] - b[i]) > 30) n++
        return n > a.size * 0.04
    }

    // ---------- Loop otomatis ----------
    private suspend fun loop() {
        var base: IntArray? = null
        var lastChange = 0L
        var done = false
        var lastApi = 0L
        while (currentCoroutineContext().isActive) {
            delay(350)
            if (!enabled) { base = null; continue }
            val f = grab() ?: continue
            val t = thumb(f)
            val now = SystemClock.elapsedRealtime()
            val b0 = base
            if (b0 == null || changed(t, b0)) {
                if (b0 != null) clearOverlay()
                base = t; lastChange = now; done = false
                continue
            }
            if (!done && now - lastChange >= 700) {
                if (now - lastApi < 3000) continue
                lastApi = now; done = true
                setState(2)
                val result = try { translateFrame(f) } catch (e: Exception) {
                    toast("Error: ${e.message}"); null
                }
                val cur = grab()?.let { thumb(it) }
                if (!result.isNullOrEmpty() && cur != null && !changed(cur, b0)) {
                    showOverlay(result)
                    delay(450)
                    grab()?.let { base = thumb(it) }
                }
                if (enabled) setState(1)
            }
        }
    }

    private suspend fun translateFrame(f: Bitmap): List<Item> {
        val vis = recognizer!!.process(InputImage.fromBitmap(f, 0)).await()
        val blocks = vis.textBlocks.filter {
            it.boundingBox != null && it.text.trim().length >= 2 && it.text.any { c -> c.isLetter() }
        }
        if (blocks.isEmpty()) return emptyList()
        val texts = blocks.map { it.text.replace("\n", " ").trim() }
        val tr = callGemini(texts)
        return blocks.indices.mapNotNull { i ->
            val r = tr.getOrNull(i)
            if (r.isNullOrBlank() || r == texts[i]) null else Item(blocks[i].boundingBox!!, r)
        }
    }

    private fun callGemini(texts: List<String>): List<String> {
        val prefs = getSharedPreferences("mt", Context.MODE_PRIVATE)
        val key = prefs.getString("key", "") ?: ""
        val model = prefs.getString("model", "gemini-2.5-flash") ?: "gemini-2.5-flash"
        val src = if (prefs.getString("lang", "ja") == "ja") "Japanese" else "English"
        val sys = "You translate manga/comic dialogue from $src into casual, natural Indonesian " +
            "(bahasa gaul sehari-hari, pakai lu/gw atau aku/kamu sesuai karakter dan suasana, jangan kaku). " +
            "Translate profanity, insults and slang faithfully with equivalent Indonesian profanity " +
            "(misal: anjir, bangsat, sialan, brengsek). Never censor or soften it. " +
            "Keep sound effects short. The input is a JSON array of OCR strings (may contain OCR typos; " +
            "infer the intended text from context; items are in rough reading order and belong to the same page). " +
            "Output ONLY a JSON array of strings with exactly the same length and order. " +
            "If an item is not real dialogue (noise, UI text, symbols), return it unchanged."

        val gen = JSONObject().put("responseMimeType", "application/json").put("temperature", 0.4)
        if (model.contains("flash")) gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        val payload = JSONObject()
            .put("systemInstruction", JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", sys))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts",
                JSONArray().put(JSONObject().put("text", JSONArray(texts).toString())))))
            .put("generationConfig", gen)

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val msg = try { JSONObject(body).getJSONObject("error").getString("message") }
                catch (e: Exception) { body.take(150) }
                throw IOException("Gemini ${r.code}: $msg")
            }
            val txt = JSONObject(body).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
            val arr = JSONArray(txt.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
            return List(arr.length()) { arr.optString(it) }
        }
    }

    // ---------- Bersih-bersih ----------
    private fun teardown() {
        running = false
        job?.cancel(); scope.cancel()
        try { layer?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { button?.let { wm.removeView(it) } } catch (_: Exception) {}
        layer = null; button = null
        try { vDisplay?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        vDisplay = null; reader = null; projection = null; lastFrame = null
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }
}
