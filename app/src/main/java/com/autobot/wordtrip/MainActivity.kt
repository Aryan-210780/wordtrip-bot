package com.autobot.wordtrip

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private val REQ_CAPTURE = 501
    private lateinit var tvStatus: TextView
    private lateinit var etPackage: EditText
    private lateinit var cbFastMode: CheckBox
    private lateinit var cbAutoRestart: CheckBox
    private lateinit var cbAutoHint: CheckBox
    private lateinit var btnCapture: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        AnagramEngine.preload(this)

        tvStatus = findViewById(R.id.tvStatus)
        etPackage = findViewById(R.id.etPackage)
        cbFastMode = findViewById(R.id.cbFastMode)
        cbAutoRestart = findViewById(R.id.cbAutoRestart)
        cbAutoHint = findViewById(R.id.cbAutoHint)
        btnCapture = findViewById(R.id.btnCapture)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            btnCapture.visibility = View.GONE
        }

        val prefs = getSharedPreferences("wt_prefs", Context.MODE_PRIVATE)
        etPackage.setText(prefs.getString("pkg", "in.playsimple.wordtrip"))
        cbFastMode.isChecked = prefs.getBoolean("fast_mode", true)
        cbAutoRestart.isChecked = prefs.getBoolean("auto_restart", false)
        cbAutoHint.isChecked = prefs.getBoolean("auto_hint", false)

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnCapture.setOnClickListener {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        }

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            prefs.edit()
                .putString("pkg", etPackage.text.toString().trim().ifEmpty { "in.playsimple.wordtrip" })
                .putBoolean("fast_mode", cbFastMode.isChecked)
                .putBoolean("auto_restart", cbAutoRestart.isChecked)
                .putBoolean("auto_hint", cbAutoHint.isChecked)
                .apply()
            Toast.makeText(this, "Settings saved!", Toast.LENGTH_SHORT).show()
            updateStatus()
        }

        findViewById<Button>(R.id.btnOpenGame).setOnClickListener {
            val pkg = etPackage.text.toString().trim().ifEmpty { "in.playsimple.wordtrip" }
            val i = packageManager.getLaunchIntentForPackage(pkg)
            if (i != null) startActivity(i)
            else Toast.makeText(this, "Word Trip installed nahi mila: $pkg", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val acc = if (BotAccessibilityService.instance != null) "ON" else "OFF"
        val cap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || ScreenCaptureService.isReady) "READY" else "NEEDED"
        val dict = if (AnagramEngine.isLoaded) "${AnagramEngine.totalWords} words" else "loading..."
        tvStatus.text = "Accessibility: $acc | Capture: $cap | Dict: $dict"
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == Activity.RESULT_OK && data != null) {
            val svc = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc)
            else startService(svc)
            Toast.makeText(this, "Screen capture ready!", Toast.LENGTH_SHORT).show()
            updateStatus()
        }
    }
}
