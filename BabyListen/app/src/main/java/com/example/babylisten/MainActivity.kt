package com.example.babylisten

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var recordings: LinearLayout
    private var player: MediaPlayer? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) startRecording()
        else status.text = "Microphone permission is required to record."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        status = TextView(this).apply {
            textSize = 18f
            text = "BabyListen\nRecord with your connected earbuds, then play recordings back through your earbuds."
        }
        val start = Button(this).apply { text = "START RECORDING" }
        val stop = Button(this).apply { text = "STOP AND SAVE" }
        val heading = TextView(this).apply {
            text = "\nSAVED RECORDINGS"
            textSize = 18f
        }
        recordings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        layout.addView(status)
        layout.addView(start)
        layout.addView(stop)
        layout.addView(heading)
        layout.addView(recordings)
        setContentView(layout)

        start.setOnClickListener { requestAndStart() }
        stop.setOnClickListener {
            startService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_STOP))
            status.text = "Stopping and saving recording…"
            status.postDelayed({ status.text = "Recording stopped. Check Saved Recordings below."; refreshRecordings() }, 800)
        }
        refreshRecordings()
    }

    override fun onResume() {
        super.onResume()
        refreshRecordings()
    }

    private fun requestAndStart() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startRecording() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startRecording() {
        val dir = File(filesDir, "recordings").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.UK).format(Date())
        val file = File(dir, "BabyListen_$stamp.m4a")
        val intent = Intent(this, MonitorService::class.java)
            .setAction(MonitorService.ACTION_START)
            .putExtra(MonitorService.EXTRA_OUTPUT, file.absolutePath)
        ContextCompat.startForegroundService(this, intent)
        status.text = "Recording… Your audio will be saved when you press STOP AND SAVE."
    }

    private fun refreshRecordings() {
        if (!::recordings.isInitialized) return
        recordings.removeAllViews()
        val dir = File(filesDir, "recordings")
        val files = dir.listFiles()?.filter { it.isFile && it.extension == "m4a" }?.sortedByDescending { it.lastModified() }.orEmpty()
        if (files.isEmpty()) {
            recordings.addView(TextView(this).apply { text = "No recordings saved yet." })
            return
        }
        files.forEach { file ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 12, 0, 12) }
            row.addView(TextView(this).apply { text = file.name; textSize = 15f })
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(Button(this@MainActivity).apply {
                text = "PLAY"
                setOnClickListener { play(file) }
            })
            actions.addView(Button(this@MainActivity).apply {
                text = "DELETE"
                setOnClickListener {
                    if (player != null) { player?.release(); player = null }
                    file.delete()
                    refreshRecordings()
                }
            })
            row.addView(actions)
            recordings.addView(row)
        }
    }

    private fun play(file: File) {
        try {
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnPreparedListener { it.start(); status.text = "Playing ${file.name}" }
                setOnCompletionListener { it.release(); player = null; status.text = "Playback finished." }
                prepareAsync()
            }
        } catch (error: Exception) {
            status.text = "Couldn't play recording: ${error.message}"
        }
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }
}
