package com.example.babylisten

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 60, 40, 40)
        }
        status = TextView(this).apply {
            textSize = 18f
            text = "BabyListen prototype\n\nThis app tests whether Android can capture audio from your Bluetooth earbud microphone. It is experimental and is not a certified baby monitor."
        }
        val start = Button(this).apply { text = "Start microphone test" }
        val stop = Button(this).apply { text = "Stop test" }
        layout.addView(status)
        layout.addView(start)
        layout.addView(stop)
        setContentView(layout)

        start.setOnClickListener { requestAndStart() }
        stop.setOnClickListener {
            stopService(Intent(this, MonitorService::class.java))
            status.text = "Stopped. Microphone is off."
        }
    }

    private fun requestAndStart() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, MonitorService::class.java))
        status.text = "Starting microphone test. Check the persistent notification for status."
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            requestAndStart()
        } else if (requestCode == 100) {
            status.text = "Microphone and notification permissions are required for the test."
        }
    }
}
