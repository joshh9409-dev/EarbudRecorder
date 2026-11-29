package com.example.babylisten

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var recordings: LinearLayout
    private var player: MediaPlayer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var playingFile: File? = null
    private var playerPrepared = false
    private var playbackSeeking = false
    private var playbackPanel: LinearLayout? = null
    private var playbackSeekBar: SeekBar? = null
    private var playbackPosition: TextView? = null
    private val playbackHandler = Handler(Looper.getMainLooper())
    private val playbackProgressRunnable = object : Runnable {
        override fun run() { updatePlaybackProgress() }
    }
    private var receiverRegistered = false
    private var recordingActive = false
    private var lastRecoveryNotice: String? = null
    private lateinit var preferences: SharedPreferences
    private var liveMonitorToggle: CheckBox? = null
    private var liveVolume: SeekBar? = null
    private var liveLevel: TextView? = null
    private var levelBars: TextView? = null
    private var meterView: LiveMeterView? = null

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action == MonitorService.ACTION_LEVEL) {
                val db = intent.getIntExtra(MonitorService.EXTRA_DB, -90)
                liveLevel?.text = "$db dBFS"
                meterView?.setLevel(db)
                return
            }
            if (intent?.action != MonitorService.ACTION_STATUS) return
            recordingActive = intent.getBooleanExtra(MonitorService.EXTRA_IS_RECORDING, false)
            status.text = intent.getStringExtra(MonitorService.EXTRA_STATUS) ?: "Ready."
            if (!recordingActive) refreshRecordings()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // Only missing permissions are requested, so RECORD_AUDIO may not be present
        // in the result map when it was already granted. Check the actual permission state.
        val microphoneGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (microphoneGranted) {
            startRecording()
            val warnings = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= 31 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                warnings.add("Bluetooth access is denied; Android may use the phone microphone.")
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                warnings.add("Notifications are disabled.")
            }
            if (warnings.isNotEmpty()) status.text = "Starting recording. " + warnings.joinToString(" ")
        } else {
            status.text = "Microphone permission is required to record."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferences = getSharedPreferences("budlisten_playback_settings", MODE_PRIVATE)
        recordingActive = getSharedPreferences(MonitorService.PREFERENCES, MODE_PRIVATE)
            .getBoolean(MonitorService.KEY_RECORDING, false)
        window.statusBarColor = Color.rgb(8, 8, 8)
        window.navigationBarColor = Color.rgb(8, 8, 8)
        window.decorView.systemUiVisibility = 0

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(16))
            setBackgroundColor(Color.rgb(8, 8, 8))
        }
        val brand = TextView(this).apply {
            text = "BUDLISTEN"
            textSize = 27f
            setTextColor(GOLD)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.08f
            gravity = Gravity.CENTER_VERTICAL
        }
        status = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.LTGRAY)
            typeface = Typeface.DEFAULT_BOLD
            text = "Ready. Connect your earbuds before recording."
            setPadding(0, dp(10), 0, dp(14))
        }
        val settingsButton = makeButton("RECORDING SETTINGS  ▼", DARK_GOLD)
        val settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = rounded(BG_CARD, GOLD, 1)
        }
        val qualityTitle = settingsLabel("RECORDING QUALITY")
        val qualityGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val qualityOptions = listOf(
            RadioButton(this).apply { id = 0; text = "Standard · 16 kHz"; setTextColor(Color.WHITE) },
            RadioButton(this).apply { id = 1; text = "High · 24 kHz"; setTextColor(Color.WHITE) },
            RadioButton(this).apply { id = 2; text = "Maximum · 44.1 kHz"; setTextColor(Color.WHITE) }
        )
        qualityOptions.forEach { qualityGroup.addView(it) }
        qualityGroup.check(preferences.getInt(KEY_QUALITY, 1).coerceIn(0, 2))
        val liveTitle = settingsLabel("LIVE MONITORING (OPTIONAL)")
        val monitorToggle = CheckBox(this).apply {
            text = "Listen to the microphone live through connected audio output"
            setTextColor(Color.WHITE)
            isChecked = preferences.getBoolean(KEY_LIVE_MONITOR, false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(KEY_LIVE_MONITOR, checked).apply()
                sendLiveMonitoringSettings(checked, liveVolume?.progress ?: 65)
            }
        }
        liveMonitorToggle = monitorToggle
        val noiseReduction = CheckBox(this).apply {
            text = "Noise reduction"
            setTextColor(Color.WHITE)
            isChecked = preferences.getBoolean(KEY_NOISE_REDUCTION, true)
            setOnCheckedChangeListener { _, checked -> preferences.edit().putBoolean(KEY_NOISE_REDUCTION, checked).apply() }
        }
        val autoLevel = CheckBox(this).apply {
            text = "Automatic voice level"
            setTextColor(Color.WHITE)
            isChecked = preferences.getBoolean(KEY_AUTO_LEVEL, false)
            setOnCheckedChangeListener { _, checked -> preferences.edit().putBoolean(KEY_AUTO_LEVEL, checked).apply() }
        }
        val volumeTitle = settingsLabel("LIVE MONITOR VOLUME")
        val volume = SeekBar(this).apply {
            max = 100
            progress = preferences.getInt(KEY_MONITOR_VOLUME, 65).coerceIn(0,100)
            progressTintList = android.content.res.ColorStateList.valueOf(GOLD)
            thumbTintList = android.content.res.ColorStateList.valueOf(RED)
            setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s:SeekBar?, value:Int, fromUser:Boolean) {
                    if (fromUser) {
                        preferences.edit().putInt(KEY_MONITOR_VOLUME, value).apply()
                        sendLiveMonitoringSettings(liveMonitorToggle?.isChecked == true, value)
                    }
                }
                override fun onStartTrackingTouch(s:SeekBar?) {}
                override fun onStopTrackingTouch(s:SeekBar?) {}
            })
        }
        liveVolume = volume
        val settingsNote = TextView(this).apply {
            text = "BabyListen records at 8 kHz on Android 10/11 for legacy Bluetooth SCO compatibility. Android 12+ uses the selected quality. Voice processing applies when the next recording starts; live monitoring can be changed during a recording."
            textSize = 12f
            setTextColor(Color.LTGRAY)
        }
        settingsPanel.addView(qualityTitle)
        settingsPanel.addView(qualityGroup)
        settingsPanel.addView(liveTitle)
        settingsPanel.addView(monitorToggle)
        settingsPanel.addView(noiseReduction)
        settingsPanel.addView(autoLevel)
        settingsPanel.addView(volumeTitle)
        settingsPanel.addView(volume)
        settingsPanel.addView(settingsNote)
        settingsPanel.visibility = View.GONE
        settingsButton.setOnClickListener {
            val show = settingsPanel.visibility != View.VISIBLE
            settingsPanel.visibility = if (show) View.VISIBLE else View.GONE
            settingsButton.text = if (show) "RECORDING SETTINGS  ▲" else "RECORDING SETTINGS  ▼"
        }
        qualityGroup.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId in 0..2) preferences.edit().putInt(KEY_QUALITY, checkedId).apply()
        }
        val liveMeterPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12),dp(10),dp(12),dp(10)); background = rounded(BG_CARD,GOLD,1)
        }
        val meterTitle = TextView(this).apply { text = "LIVE NOISE LEVEL"; setTextColor(GOLD); textSize=14f; typeface=Typeface.DEFAULT_BOLD }
        val meterRow = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
        val meterDb = TextView(this).apply { text="-- dBFS"; setTextColor(Color.WHITE); textSize=20f; typeface=Typeface.DEFAULT_BOLD }
        val meter = LiveMeterView(this).apply { layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply { marginStart = dp(16) } }
        liveLevel=meterDb; meterView=meter
        meterRow.addView(meterDb); meterRow.addView(meter)
        val meterCaption = TextView(this).apply { text="INPUT SIGNAL  ·  LIVE"; setTextColor(0xFF9A9A9A.toInt()); textSize=10f; letterSpacing=.12f; setPadding(0,dp(5),0,0) }
        liveMeterPanel.addView(meterTitle); liveMeterPanel.addView(meterRow); liveMeterPanel.addView(meterCaption)
        val start = makeButton("START RECORDING", RED)
        val stop = makeButton("STOP AND SAVE", GOLD)
        val playbackTimeLabel = TextView(this).apply {
            text = "00:00 / 00:00"
            textSize = 13f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        val playbackSeek = SeekBar(this).apply {
            max = 1
            progressTintList = android.content.res.ColorStateList.valueOf(GOLD)
            thumbTintList = android.content.res.ColorStateList.valueOf(RED)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && playerPrepared) {
                        val duration = player?.duration?.toLong() ?: 0L
                        playbackPosition?.text = "${formatDuration(progress.toLong())} / ${formatDuration(duration)}"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    playbackSeeking = true
                }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    playbackSeeking = false
                    val active = player
                    if (active != null && playerPrepared) {
                        try {
                            active.seekTo(seekBar?.progress ?: 0)
                            updatePlaybackProgress()
                        } catch (_: Exception) {
                            status.text = "Couldn't seek within this recording."
                        }
                    }
                }
            })
        }
        val playbackControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(6))
            background = rounded(BG_CARD, GOLD, 1)
            visibility = View.GONE
            addView(playbackTimeLabel)
            addView(playbackSeek)
        }
        playbackPanel = playbackControls
        playbackSeekBar = playbackSeek
        playbackPosition = playbackTimeLabel
        val heading = TextView(this).apply {
            text = "SAVED RECORDINGS"
            textSize = 19f
            setTextColor(GOLD)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setPadding(0, dp(22), 0, dp(12))
        }
        recordings = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
            setBackgroundColor(Color.rgb(8, 8, 8))
        }
        val scrollView = ScrollView(this).apply {
            isFillViewport = true
            addView(recordings)
            setBackgroundColor(Color.rgb(8, 8, 8))
        }

        layout.addView(brand)
        layout.addView(status)
        layout.addView(settingsButton, matchWidth())
        layout.addView(settingsPanel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(9) })
        layout.addView(liveMeterPanel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin=dp(10) })
        layout.addView(start, matchWidth())
        layout.addView(stop, matchWidth())
        layout.addView(playbackControls, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(9) })
        layout.addView(heading)
        layout.addView(scrollView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(layout)

        start.setOnClickListener { requestAndStart() }
        stop.setOnClickListener {
            startService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_STOP))
            status.text = "Stopping and saving recording…"
        }
        refreshRecordings()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply { addAction(MonitorService.ACTION_STATUS); addAction(MonitorService.ACTION_LEVEL) }
        ContextCompat.registerReceiver(this, statusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        recordingActive = getSharedPreferences(MonitorService.PREFERENCES, MODE_PRIVATE)
            .getBoolean(MonitorService.KEY_RECORDING, false)
        startService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_QUERY))
        status.text = getSharedPreferences(MonitorService.PREFERENCES, MODE_PRIVATE)
            .getString(MonitorService.KEY_STATUS, status.text.toString()) ?: status.text.toString()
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

    private fun sendLiveMonitoringSettings(enabled: Boolean, volume: Int) {
        if (!recordingActive) return
        val intent = Intent(this, MonitorService::class.java)
            .setAction(MonitorService.ACTION_SET_MONITOR)
            .putExtra(MonitorService.EXTRA_LIVE_MONITOR, enabled)
            .putExtra(MonitorService.EXTRA_MONITOR_VOLUME, volume.coerceIn(0, 100))
        try {
            startService(intent)
        } catch (error: Exception) {
            status.text = "Couldn't update live monitoring: ${error.message ?: "unknown error"}"
        }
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
        val file = File(dir, "BudListen_$stamp.wav")
        val intent = Intent(this, MonitorService::class.java)
            .setAction(MonitorService.ACTION_START)
            .putExtra(MonitorService.EXTRA_OUTPUT, file.absolutePath)
            .putExtra(MonitorService.EXTRA_QUALITY, preferences.getInt(KEY_QUALITY, 1).coerceIn(0, 2))
            .putExtra(MonitorService.EXTRA_LIVE_MONITOR, preferences.getBoolean(KEY_LIVE_MONITOR, false))
            .putExtra(MonitorService.EXTRA_MONITOR_VOLUME, preferences.getInt(KEY_MONITOR_VOLUME, 65))
            .putExtra(MonitorService.EXTRA_NOISE_REDUCTION, preferences.getBoolean(KEY_NOISE_REDUCTION, true))
            .putExtra(MonitorService.EXTRA_AUTO_LEVEL, preferences.getBoolean(KEY_AUTO_LEVEL, false))
        try {
            ContextCompat.startForegroundService(this, intent)
            status.text = "Starting recording…"
        } catch (error: Exception) {
            status.text = "Couldn't start recording: ${error.message ?: "unknown error"}"
        }
    }

    private fun recoverInterruptedRecordings() {
        if (recordingActive) return
        val directory = File(filesDir, "recordings")
        val pendingFiles = directory.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".wav.pending", ignoreCase = true) }
            .orEmpty()
        var recoveredCount = 0
        var retainedCount = 0

        pendingFiles.forEach { pending ->
            try {
                val validWav = RandomAccessFile(pending, "rw").use { file ->
                    if (file.length() <= 44L) return@use false
                    val header = ByteArray(44)
                    file.seek(0)
                    file.readFully(header)
                    fun ascii(offset: Int, length: Int) = String(header, offset, length, Charsets.US_ASCII)
                    fun unsignedShort(offset: Int): Int =
                        (header[offset].toInt() and 0xff) or ((header[offset + 1].toInt() and 0xff) shl 8)
                    fun unsignedInt(offset: Int): Long =
                        (header[offset].toLong() and 0xffL) or
                        ((header[offset + 1].toLong() and 0xffL) shl 8) or
                        ((header[offset + 2].toLong() and 0xffL) shl 16) or
                        ((header[offset + 3].toLong() and 0xffL) shl 24)

                    val sampleRate = unsignedInt(24)
                    val supportedHeader = ascii(0, 4) == "RIFF" && ascii(8, 4) == "WAVE" &&
                        ascii(12, 4) == "fmt " && ascii(36, 4) == "data" &&
                        unsignedInt(16) == 16L && unsignedShort(20) == 1 &&
                        unsignedShort(22) == 1 && unsignedShort(34) == 16 &&
                        sampleRate in listOf(8000L, 16000L, 24000L, 44100L)
                    if (!supportedHeader) return@use false

                    val maxDataBytes = 0xFFFF_FFFFL - 36L
                    val dataBytes = (minOf(file.length() - 44L, maxDataBytes) / 2L) * 2L
                    if (dataBytes <= 0L) return@use false
                    file.setLength(44L + dataBytes)

                    // Rebuild the complete canonical PCM header, not just the size fields.
                    // This repairs byte-rate and block-align fields if the process stopped
                    // while the original header was being written.
                    val rate = sampleRate.toInt()
                    file.seek(0)
                    file.writeBytes("RIFF")
                    writeLittleEndianInt(file, (36L + dataBytes).toInt())
                    file.writeBytes("WAVE")
                    file.writeBytes("fmt ")
                    writeLittleEndianInt(file, 16)
                    writeLittleEndianShort(file, 1)
                    writeLittleEndianShort(file, 1)
                    writeLittleEndianInt(file, rate)
                    writeLittleEndianInt(file, rate * 2)
                    writeLittleEndianShort(file, 2)
                    writeLittleEndianShort(file, 16)
                    file.writeBytes("data")
                    writeLittleEndianInt(file, dataBytes.toInt())
                    file.fd.sync()
                    true
                }
                if (!validWav) {
                    if (pending.length() > 44L) {
                        // Preserve non-empty audio whose header cannot currently be repaired.
                        // A later app version or manual recovery may still be able to salvage it.
                        retainedCount++
                    } else {
                        // No audio payload exists, so this is only an empty interrupted file.
                        pending.delete()
                    }
                    return@forEach
                }

                val originalName = pending.name.removeSuffix(".pending")
                var destination = File(directory, originalName)
                var suffix = 1
                while (destination.exists()) {
                    destination = File(directory, originalName.removeSuffix(".wav") + "_recovered_" + suffix + ".wav")
                    suffix++
                }
                if (pending.renameTo(destination)) recoveredCount++ else retainedCount++
            } catch (_: Exception) {
                // Keep an unreadable pending file for another recovery attempt.
                retainedCount++
            }
        }

        val notice = when {
            recoveredCount > 0 && retainedCount > 0 ->
                "Recovered $recoveredCount recording(s). $retainedCount pending recording(s) were kept but need manual recovery."
            recoveredCount > 0 ->
                "Recovered $recoveredCount interrupted recording(s)."
            retainedCount > 0 ->
                "$retainedCount pending recording(s) could not be recovered automatically and were kept in app storage."
            else -> null
        }
        if (notice != null && notice != lastRecoveryNotice) {
            Toast.makeText(this, notice, Toast.LENGTH_LONG).show()
        }
        lastRecoveryNotice = notice
    }

    private fun writeLittleEndianInt(file: RandomAccessFile, value: Int) {
        file.write(value and 0xff)
        file.write((value ushr 8) and 0xff)
        file.write((value ushr 16) and 0xff)
        file.write((value ushr 24) and 0xff)
    }

    private fun writeLittleEndianShort(file: RandomAccessFile, value: Int) {
        file.write(value and 0xff)
        file.write((value ushr 8) and 0xff)
    }
    private fun refreshRecordings() {
        if (!::recordings.isInitialized) return
        recoverInterruptedRecordings()
        recordings.removeAllViews()
        val files = File(filesDir, "recordings").listFiles()
            ?.filter { it.isFile && (it.extension.equals("m4a", ignoreCase = true) || it.extension.equals("wav", ignoreCase = true)) }
            ?.sortedByDescending { it.lastModified() }.orEmpty()

        if (files.isEmpty()) {
            recordings.addView(TextView(this).apply {
                text = "No recordings saved yet."
                setTextColor(Color.LTGRAY)
                textSize = 15f
                setPadding(0, dp(12), 0, dp(12))
            })
            return
        }

        files.forEach { file ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(12))
                background = rounded(BG_CARD, GOLD, 1)
            }
            val name = TextView(this).apply {
                text = file.nameWithoutExtension
                textSize = 14f
                setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
            }
            val duration = TextView(this).apply {
                text = "Length: ${formatDuration(getDuration(file))}"
                textSize = 13f
                setTextColor(GOLD)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(5), 0, dp(10))
            }
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val isCurrentPlayback = playingFile?.absolutePath == file.absolutePath && player != null
            val playPauseLabel = when {
                isCurrentPlayback && !playerPrepared -> "PREPARING…"
                isCurrentPlayback && player?.isPlaying == true -> "PAUSE"
                else -> "PLAY"
            }
            val playPause = makeButton(playPauseLabel, RED)
            val delete = makeButton("DELETE", DARK_GOLD)
            actions.addView(playPause, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
            actions.addView(delete, LinearLayout.LayoutParams(0, dp(44), 1f))
            val settingLabel = TextView(this).apply {
                text = "PLAYBACK ENHANCEMENT"
                textSize = 12f
                setTextColor(GOLD)
                typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                setPadding(0, dp(12), 0, 0)
            }
            val boost = preferences.getInt(boostKey(file), 0).coerceIn(0, MAX_BOOST_MB)
            val boostValue = TextView(this).apply {
                text = "Volume boost: +${boost / 1000f} dB (maximum +3 dB)"
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
            }
            val slider = SeekBar(this).apply {
                max = MAX_BOOST_MB
                progress = boost
                progressTintList = android.content.res.ColorStateList.valueOf(GOLD)
                thumbTintList = android.content.res.ColorStateList.valueOf(RED)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val safe = progress.coerceIn(0, MAX_BOOST_MB)
                        boostValue.text = "Volume boost: +${safe / 1000f} dB (maximum +3 dB)"
                        if (fromUser) {
                            preferences.edit().putInt(boostKey(file), safe).apply()
                            if (playingFile?.absolutePath == file.absolutePath) applyPlaybackBoost(safe)
                        }
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            playPause.setOnClickListener {
                if (playingFile?.absolutePath == file.absolutePath && player != null) {
                    if (playerPrepared) togglePause()
                    else status.text = "Preparing playback…"
                } else {
                    play(file)
                }
            }
            delete.setOnClickListener {
                if (playingFile?.absolutePath == file.absolutePath) stopCurrentPlayback()
                preferences.edit().remove(boostKey(file)).apply()
                if (file.delete()) refreshRecordings()
                else Toast.makeText(this@MainActivity, "Couldn't delete that recording.", Toast.LENGTH_SHORT).show()
            }
            card.addView(name)
            card.addView(duration)
            card.addView(actions)
            card.addView(settingLabel)
            card.addView(boostValue)
            card.addView(slider)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            recordings.addView(card, params)
        }
    }

    private fun getDuration(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun formatDuration(milliseconds: Long): String {
        val totalSeconds = (milliseconds / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) String.format(Locale.UK, "%d:%02d:%02d", hours, minutes, seconds)
        else String.format(Locale.UK, "%02d:%02d", minutes, seconds)
    }

    private fun boostKey(file: File) = "boost_${file.name}"

    private fun play(file: File) {
        stopCurrentPlayback()
        val candidate = MediaPlayer()
        player = candidate
        playingFile = file
        playerPrepared = false
        candidate.setOnPreparedListener {
            if (player === it) {
                playerPrepared = true
                applyPlaybackBoost(preferences.getInt(boostKey(file), 0).coerceIn(0, MAX_BOOST_MB))
                val duration = it.duration.coerceAtLeast(1)
                playbackSeekBar?.max = duration
                playbackSeekBar?.progress = 0
                playbackPosition?.text = "00:00 / ${formatDuration(duration.toLong())}"
                playbackPanel?.visibility = View.VISIBLE
                it.start()
                status.text = "Playing ${file.name}"
                playbackHandler.removeCallbacks(playbackProgressRunnable)
                playbackHandler.post(playbackProgressRunnable)
                refreshRecordings()
            }
        }
        candidate.setOnSeekCompleteListener {
            if (player === it) updatePlaybackProgress()
        }
        candidate.setOnCompletionListener {
            if (player === it) {
                player = null
                playingFile = null
                playerPrepared = false
                clearPlaybackUi()
                releasePlaybackBoost()
                it.release()
                status.text = "Playback finished."
                refreshRecordings()
            }
        }
        candidate.setOnErrorListener { mediaPlayer, what, extra ->
            if (player === mediaPlayer) {
                player = null
                playingFile = null
                playerPrepared = false
                clearPlaybackUi()
                releasePlaybackBoost()
                status.text = "Playback failed (error $what, $extra)."
                refreshRecordings()
            }
            mediaPlayer.release()
            true
        }
        try {
            candidate.setDataSource(file.absolutePath)
            candidate.prepareAsync()
            status.text = "Preparing playback…"
            refreshRecordings()
        } catch (error: Exception) {
            if (player === candidate) stopCurrentPlayback() else candidate.release()
            status.text = "Couldn't play recording: ${error.message ?: "unknown error"}"
        }
    }

    private fun updatePlaybackProgress() {
        val active = player ?: return
        if (!playerPrepared) return
        try {
            val duration = active.duration.coerceAtLeast(1)
            val position = active.currentPosition.coerceIn(0, duration)
            if (!playbackSeeking) playbackSeekBar?.progress = position
            playbackPosition?.text = "${formatDuration(position.toLong())} / ${formatDuration(duration.toLong())}"
            if (active.isPlaying) playbackHandler.postDelayed(playbackProgressRunnable, 500)
        } catch (_: Exception) {
            status.text = "Playback progress is temporarily unavailable."
        }
    }

    private fun clearPlaybackUi() {
        playbackHandler.removeCallbacks(playbackProgressRunnable)
        playbackSeekBar?.progress = 0
        playbackPosition?.text = "00:00 / 00:00"
        playbackPanel?.visibility = View.GONE
        playbackSeeking = false
    }

    private fun togglePause() {
        val active = player ?: return
        if (!playerPrepared) {
            status.text = "Preparing playback…"
            return
        }
        try {
            if (active.isPlaying) {
                active.pause()
                playbackHandler.removeCallbacks(playbackProgressRunnable)
                status.text = "Playback paused."
            } else {
                active.start()
                playbackHandler.removeCallbacks(playbackProgressRunnable)
                playbackHandler.post(playbackProgressRunnable)
                status.text = "Playback resumed."
            }
        } catch (_: Exception) {
            status.text = "Playback control is not available yet."
        }
        refreshRecordings()
    }

    private fun applyPlaybackBoost(millibels: Int) {
        val safeGain = millibels.coerceIn(0, MAX_BOOST_MB)
        try {
            if (loudnessEnhancer == null && player != null) {
                loudnessEnhancer = LoudnessEnhancer(player!!.audioSessionId)
            }
            loudnessEnhancer?.setTargetGain(safeGain)
            loudnessEnhancer?.enabled = true
        } catch (_: Exception) {
            status.text = "Playback enhancement is unavailable on this device."
        }
    }

    private fun releasePlaybackBoost() {
        try { loudnessEnhancer?.release() } catch (_: Exception) {}
        loudnessEnhancer = null
    }

    private fun stopCurrentPlayback() {
        val active = player
        player = null
        playingFile = null
        playerPrepared = false
        clearPlaybackUi()
        releasePlaybackBoost()
        if (active != null) {
            try { if (active.isPlaying) active.stop() } catch (_: Exception) {}
            try { active.release() } catch (_: Exception) {}
        }
    }


    private class LiveMeterView(context: android.content.Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF303030.toInt() }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bounds = RectF()
        private var level = -90
        fun setLevel(value: Int) { level = value.coerceIn(-90, 0); invalidate() }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val h = height.toFloat()
            val w = width.toFloat()
            if (w <= 0f || h <= 0f) return
            val count = 30
            val gap = 3f * resources.displayMetrics.density
            val segW = (w - gap * (count - 1)) / count
            val active = (((level + 90) / 90f) * count).toInt().coerceIn(0, count)
            for (i in 0 until count) {
                val left = i * (segW + gap)
                bounds.set(left, h * .18f, left + segW, h * .82f)
                canvas.drawRoundRect(bounds, h * .18f, h * .18f, trackPaint)
                if (i < active) {
                    fillPaint.color = when {
                        i >= 25 -> 0xFFFF4B4B.toInt()
                        i >= 19 -> 0xFFFFB547.toInt()
                        else -> 0xFF45D483.toInt()
                    }
                    canvas.drawRoundRect(bounds, h * .18f, h * .18f, fillPaint)
                }
            }
        }
    }

    private fun settingsLabel(label: String) = TextView(this).apply {
        text = label
        textSize = 13f
        setTextColor(GOLD)
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(7))
    }

    private fun makeButton(label: String, fill: Int): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(if (fill == GOLD || fill == DARK_GOLD) Color.BLACK else Color.WHITE)
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        background = rounded(fill, fill, 0)
        minHeight = dp(46)
        stateListAnimator = null
    }

    private fun rounded(fill: Int, stroke: Int, strokeWidth: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(9).toFloat()
        if (strokeWidth > 0) setStroke(dp(strokeWidth), stroke)
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, dp(50)
    ).apply { bottomMargin = dp(9) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        stopCurrentPlayback()
        super.onDestroy()
    }

    companion object {
        private const val MAX_BOOST_MB = 3000
        private const val KEY_QUALITY = "recording_quality"
        private const val KEY_LIVE_MONITOR = "live_monitor"
        private const val KEY_MONITOR_VOLUME = "monitor_volume"
        private const val KEY_NOISE_REDUCTION = "noise_reduction"
        private const val KEY_AUTO_LEVEL = "automatic_voice_level"
        private const val RED = 0xFFB51224.toInt()
        private const val GOLD = 0xFFD6AE45.toInt()
        private const val DARK_GOLD = 0xFFC49A32.toInt()
        private const val BG_CARD = 0xFF171717.toInt()
    }
}
