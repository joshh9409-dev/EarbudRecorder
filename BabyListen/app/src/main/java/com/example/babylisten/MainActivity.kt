package com.example.babylisten

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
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
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var playbackBoostMb = 3000
    private lateinit var volumeLabel: TextView
    private var playingFile: File? = null
    private var receiverRegistered = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != MonitorService.ACTION_STATUS) return
            status.text = intent.getStringExtra(MonitorService.EXTRA_STATUS) ?: "Ready."
            if (!intent.getBooleanExtra(MonitorService.EXTRA_IS_RECORDING, false)) {
                refreshRecordings()
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            startRecording()
            if (Build.VERSION.SDK_INT >= 31 && result[Manifest.permission.BLUETOOTH_CONNECT] == false) {
                status.text = "Recording started without Bluetooth access. Android may use the phone microphone."
            }
            if (Build.VERSION.SDK_INT >= 33 && result[Manifest.permission.POST_NOTIFICATIONS] == false) {
                status.text = "Starting recording. Notifications are disabled, so the recording notification may be hidden."
            }
        } else {
            status.text = "Microphone permission is required to record."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 24)
        }
        status = TextView(this).apply {
            textSize = 18f
            text = "BabyListen\nRecord with your connected earbuds, then play saved recordings through your earbuds."
        }
        val start = Button(this).apply { text = "START RECORDING" }
        val stop = Button(this).apply { text = "STOP AND SAVE" }
        val stopPlayback = Button(this).apply { text = "STOP PLAYBACK" }
        volumeLabel = TextView(this).apply { text = "Playback boost: 3 dB"; textSize = 16f }
        val volumeBoost = SeekBar(this).apply {
            max = 6000
            progress = playbackBoostMb
            contentDescription = "Playback volume boost"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    playbackBoostMb = progress
                    volumeLabel.text = "Playback boost: ${progress / 1000f} dB"
                    applyPlaybackBoost()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        val heading = TextView(this).apply {
            text = "\nSAVED RECORDINGS"
            textSize = 18f
        }
        recordings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scrollView = ScrollView(this).apply {
            addView(recordings)
        }

        layout.addView(status)
        layout.addView(start)
        layout.addView(stop)
        layout.addView(stopPlayback)
        layout.addView(volumeLabel)
        layout.addView(volumeBoost)
        layout.addView(heading)
        layout.addView(
            scrollView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        setContentView(layout)

        start.setOnClickListener { requestAndStart() }
        stop.setOnClickListener {
            startService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_STOP))
            status.text = "Stopping and saving recording…"
        }
        stopPlayback.setOnClickListener { stopPlayback() }
        refreshRecordings()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(MonitorService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        receiverRegistered = true
        startService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_QUERY))
        status.text = getSharedPreferences(MonitorService.PREFERENCES, MODE_PRIVATE)
            .getString(MonitorService.KEY_STATUS, status.text.toString())
            ?: status.text.toString()
        refreshRecordings()
    }

    override fun onResume() {
        super.onResume()
        refreshRecordings()
    }

    override fun onStop() {
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        super.onStop()
    }

    private fun requestAndStart() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startRecording() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startRecording() {
        val dir = File(filesDir, "recordings").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.UK).format(Date())
        val file = File(dir, "BabyListen_$stamp.m4a")
        val intent = Intent(this, MonitorService::class.java)
            .setAction(MonitorService.ACTION_START)
            .putExtra(MonitorService.EXTRA_OUTPUT, file.absolutePath)
        try {
            ContextCompat.startForegroundService(this, intent)
            status.text = "Starting recording…"
        } catch (error: Exception) {
            status.text = "Couldn't start recording: ${error.message ?: "unknown error"}"
        }
    }

    private fun refreshRecordings() {
        if (!::recordings.isInitialized) return
        recordings.removeAllViews()
        val dir = File(filesDir, "recordings")
        val files = dir.listFiles()
            ?.filter { it.isFile && it.extension.equals("m4a", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

        if (files.isEmpty()) {
            recordings.addView(TextView(this).apply { text = "No recordings saved yet." })
            return
        }

        files.forEach { file ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 12, 0, 12)
            }
            row.addView(TextView(this).apply {
                text = file.name
                textSize = 15f
            })
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(Button(this@MainActivity).apply {
                text = "PLAY"
                setOnClickListener { play(file) }
            })
            actions.addView(Button(this@MainActivity).apply {
                text = "DELETE"
                setOnClickListener {
                    if (playingFile?.absolutePath == file.absolutePath) stopPlayback()
                    if (file.delete()) {
                        refreshRecordings()
                    } else {
                        Toast.makeText(this@MainActivity, "Couldn't delete that recording.", Toast.LENGTH_SHORT).show()
                    }
                }
            })
            row.addView(actions)
            recordings.addView(row)
        }
    }

    private fun play(file: File) {
        stopPlayback()
        val candidate = MediaPlayer()
        player = candidate
        playingFile = file

        candidate.setOnPreparedListener {
            if (player === it) {
                try {
                    loudnessEnhancer?.release()
                    loudnessEnhancer = LoudnessEnhancer(it.audioSessionId).apply {
                        setTargetGain(playbackBoostMb)
                        enabled = true
                    }
                } catch (_: Exception) {
                    loudnessEnhancer = null
                    status.text = "Playing without extra volume boost."
                }
                it.start()
                status.text = "Playing ${file.name}"
            }
        }
        candidate.setOnCompletionListener {
            if (player === it) {
                player = null
                playingFile = null
                releasePlaybackBoost()
                it.release()
                status.text = "Playback finished."
            }
        }
        candidate.setOnErrorListener { mediaPlayer, what, extra ->
            if (player === mediaPlayer) {
                player = null
                playingFile = null
            }
            releasePlaybackBoost()
            mediaPlayer.release()
            status.text = "Playback failed (error $what, $extra)."
            true
        }

        try {
            candidate.setDataSource(file.absolutePath)
            candidate.prepareAsync()
            status.text = "Preparing playback…"
        } catch (error: Exception) {
            if (player === candidate) {
                player = null
                playingFile = null
            }
            candidate.release()
            status.text = "Couldn't play recording: ${error.message ?: "unknown error"}"
        }
    }

    private fun applyPlaybackBoost() {
        try {
            loudnessEnhancer?.setTargetGain(playbackBoostMb)
        } catch (_: Exception) {
            status.text = "Playback boost is unavailable on this device."
        }
    }

    private fun releasePlaybackBoost() {
        try {
            loudnessEnhancer?.release()
        } catch (_: Exception) {
            // The audio effect may already have been released.
        }
        loudnessEnhancer = null
    }

    private fun stopPlayback() {
        val active = player
        player = null
        playingFile = null
        releasePlaybackBoost()
        if (active != null) {
            try {
                if (active.isPlaying) active.stop()
            } catch (_: Exception) {
                // The player may still be preparing or may already have stopped.
            }
            active.release()
        }
    }

    override fun onDestroy() {
        stopPlayback()
        super.onDestroy()
    }
}
