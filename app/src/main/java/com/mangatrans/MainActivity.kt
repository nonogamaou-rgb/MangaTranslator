package com.mangatrans

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private lateinit var prefs: SharedPreferences

    private val projLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val data = r.data
            if (r.resultCode == RESULT_OK && data != null) {
                val i = Intent(this, TranslatorService::class.java)
                    .setAction(TranslatorService.ACTION_START)
                    .putExtra(TranslatorService.EXTRA_CODE, r.resultCode)
                    .putExtra(TranslatorService.EXTRA_DATA, data)
                ContextCompat.startForegroundService(this, i)
                Toast.makeText(this, "Aktif! Buka manga lu, tap tombol T", Toast.LENGTH_LONG).show()
                moveTaskToBack(true)
            }
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("mt", Context.MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(20))
        }
        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, dp(14), 0, dp(4)) }

        val title = TextView(this).apply { text = "Manga Translator"; textSize = 24f }
        val keyEt = EditText(this).apply {
            hint = "Gemini API key"; setText(prefs.getString("key", ""))
            setSingleLine()
        }
        val modelEt = EditText(this).apply {
            setText(prefs.getString("model", "gemini-2.5-flash")); setSingleLine()
        }
        val rg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbEn = RadioButton(this).apply { text = "Inggris → Indo"; id = 1001 }
        val rbJa = RadioButton(this).apply { text = "Jepang → Indo"; id = 1002 }
        rg.addView(rbEn); rg.addView(rbJa)
        if (prefs.getString("lang", "ja") == "ja") rbJa.isChecked = true else rbEn.isChecked = true

        val start = Button(this).apply { text = "MULAI" }
        val stop = Button(this).apply { text = "STOP" }
        val info = TextView(this).apply {
            text = "Cara pakai:\n1. Isi API key (gratis di aistudio.google.com/apikey)\n" +
                "2. Pilih bahasa, tekan MULAI, izinkan semua permission\n" +
                "3. Buka app manga lu. Tap tombol T (hijau = ON) sekali aja.\n" +
                "4. Scroll aja terus, terjemahan muncul otomatis pas scroll berhenti.\n" +
                "Tombol T bisa digeser. Tap lagi buat OFF."
            setPadding(0, dp(20), 0, 0)
        }

        listOf(title, label("API key"), keyEt, label("Model Gemini"), modelEt,
            label("Bahasa manga"), rg, start, stop, info).forEach {
            root.addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        setContentView(ScrollView(this).apply { addView(root) })

        start.setOnClickListener {
            val key = keyEt.text.toString().trim()
            if (key.isEmpty()) { toast("Isi API key dulu"); return@setOnClickListener }
            prefs.edit().putString("key", key)
                .putString("model", modelEt.text.toString().trim().ifEmpty { "gemini-2.5-flash" })
                .putString("lang", if (rbJa.isChecked) "ja" else "en").apply()

            if (!Settings.canDrawOverlays(this)) {
                toast("Izinkan 'Tampil di atas app lain', lalu tekan MULAI lagi")
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            val mpm = getSystemService(MediaProjectionManager::class.java)
            projLauncher.launch(mpm.createScreenCaptureIntent())
        }
        stop.setOnClickListener {
            startService(Intent(this, TranslatorService::class.java).setAction(TranslatorService.ACTION_STOP))
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
