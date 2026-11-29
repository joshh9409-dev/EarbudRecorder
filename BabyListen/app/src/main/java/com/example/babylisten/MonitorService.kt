package com.example.babylisten

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.NoiseSuppressor
import android.media.audiofx.AutomaticGainControl
import android.os.*
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt

class MonitorService : Service() {
    private var capture: AudioRecord? = null
    @Volatile private var playback: AudioTrack? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var automaticGain: AutomaticGainControl? = null
    private var worker: Thread? = null
    private val stopping = AtomicBoolean(false)
    @Volatile private var monitoring = false
    @Volatile private var monitorVolume = 0.65f
    private var pendingPath: String? = null
    private var finalPath: String? = null
    private var sampleRate = 24000
    private var noiseReductionEnabled = true
    private var autoLevelEnabled = false
    private var startedAt = 0L
    private var audioManager: AudioManager? = null
    private var previousMode = AudioManager.MODE_NORMAL
    private var previousCommunicationDevice: AudioDeviceInfo? = null
    private var communicationDeviceChanged = false
    private var legacyScoRequested = false
    private var legacyScoReceiver: BroadcastReceiver? = null
    private var bluetoothReconnectCallback: AudioDeviceCallback? = null
    private var microphoneRouteLabel = "Android has not confirmed the active microphone route yet"
    private var foregroundStarted = false
    private var finalizationRetryPosted = false
    private var pendingStopReason: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val finalizationRetry = object : Runnable {
        override fun run() {
            finalizationRetryPosted = false
            stopAndSave(pendingStopReason)
        }
    }
    private val timer = object : Runnable {
        override fun run() {
            if (capture != null) {
                val seconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000).coerceAtLeast(0)
                reportStatus(recordingStatus(), true)
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (capture != null) { reportStatus("A recording is already running.", true); return START_NOT_STICKY }
                val path = intent.getStringExtra(EXTRA_OUTPUT)
                if (path.isNullOrBlank()) { reportStatus("No output file was provided.", false); stopSelf(); return START_NOT_STICKY }
                try {
                    startForeground(NOTIFICATION_ID, notification("Preparing recording…"))
                    foregroundStarted = true
                } catch (error: Exception) {
                    reportStatus("Recording could not start: ${error.message ?: "foreground microphone service unavailable"}", false)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                reportStatus("Preparing recording…", true)
                monitoring = intent.getBooleanExtra(EXTRA_LIVE_MONITOR, false)
                monitorVolume = intent.getIntExtra(EXTRA_MONITOR_VOLUME, 65).coerceIn(0,100) / 100f
                val selectedSampleRate = when(intent.getIntExtra(EXTRA_QUALITY,1).coerceIn(0,2)) { 0 -> 16000; 1 -> 24000; else -> 44100 }
                // Legacy Bluetooth SCO input on Android 10/11 is documented for 8 kHz mono.
                // Use that rate for the whole capture session so the headset microphone can route.
                sampleRate = if (Build.VERSION.SDK_INT < 31) 8000 else selectedSampleRate
                noiseReductionEnabled = intent.getBooleanExtra(EXTRA_NOISE_REDUCTION, true)
                autoLevelEnabled = intent.getBooleanExtra(EXTRA_AUTO_LEVEL, false)
                beginCapture(path)
            }
            ACTION_STOP -> stopAndSave()
            ACTION_QUERY -> if (capture != null) reportStatus(recordingStatus(), true) else {
                reportStatus("Ready. No recording is running.", false); stopSelf(startId)
            }
            ACTION_SET_MONITOR -> {
                val requested = intent.getBooleanExtra(EXTRA_LIVE_MONITOR, false)
                val requestedVolume = intent.getIntExtra(EXTRA_MONITOR_VOLUME, (monitorVolume * 100).toInt()).coerceIn(0, 100) / 100f
                if (capture == null) {
                    reportStatus("No active recording to update.", false)
                    stopSelf(startId)
                } else if (requested && playback == null) {
                    monitoring = false
                    monitorVolume = requestedVolume
                    reportStatus("Recording from $microphoneRouteLabel · Live monitoring unavailable. Recording continues.", true)
                } else {
                    monitoring = requested
                    monitorVolume = requestedVolume
                    val volumeUpdated = try {
                        playback?.setVolume(if (monitoring) monitorVolume else 0f)
                        true
                    } catch (error: Exception) {
                        Log.w(TAG, "Could not update live monitor volume", error)
                        false
                    }
                    if (volumeUpdated) {
                        reportStatus(recordingStatus(), true)
                    } else {
                        monitoring = false
                        reportStatus("Recording from $microphoneRouteLabel · Live monitoring could not be updated. Recording continues.", true)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun beginCapture(path: String) {
        val pending = File("$path.pending")
        microphoneRouteLabel = "Android has not confirmed the active microphone route yet"
        var candidateRecorder: AudioRecord? = null
        var candidateTrack: AudioTrack? = null
        var pendingOwnedByAttempt = false
        try {
            File(path).parentFile?.mkdirs()
            // Never overwrite an interrupted recording that happens to share this path.
            // createNewFile() makes the ownership check atomic.
            if (!pending.createNewFile()) {
                throw IllegalStateException("An unfinished recording already uses this filename; it was preserved.")
            }
            pendingOwnedByAttempt = true
            val manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = manager
            previousMode = manager.mode
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT < 31) {
                // Android 10/11 require an explicit SCO request before a Bluetooth
                // headset microphone can become an active AudioRecord input.
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                        when (intent.getIntExtra(
                            AudioManager.EXTRA_SCO_AUDIO_STATE,
                            AudioManager.SCO_AUDIO_STATE_ERROR
                        )) {
                            AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                                val activeRecorder = capture ?: return
                                selectLegacyBluetoothInput(manager, activeRecorder)
                                reportMicrophoneRoute(activeRecorder.routedDevice)
                            }
                            AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                                capture?.let { reportMicrophoneRoute(it.routedDevice) }
                            }
                        }
                    }
                }
                try {
                    ContextCompat.registerReceiver(
                        this,
                        receiver,
                        IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                        ContextCompat.RECEIVER_EXPORTED
                    )
                    legacyScoReceiver = receiver
                } catch (receiverError: Exception) {
                    Log.w(TAG, "Could not observe legacy Bluetooth SCO state", receiverError)
                }
                // Do not take ownership of an SCO route another app already requested.
                // Otherwise cleanup below could disconnect that app when BabyListen stops.
                if (!manager.isBluetoothScoOn) {
                    try {
                        manager.startBluetoothSco()
                        legacyScoRequested = true
                        manager.isBluetoothScoOn = true
                    } catch (scoError: Exception) {
                        Log.w(TAG, "Could not start legacy Bluetooth SCO; Android may use the phone microphone", scoError)
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 31 &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                previousCommunicationDevice = manager.communicationDevice
                val device = manager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= 33 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
                if (device != null) {
                    communicationDeviceChanged = manager.setCommunicationDevice(device)
                    if (!communicationDeviceChanged) {
                        Log.w(TAG, "Android rejected the Bluetooth communication output route")
                    }
                }
            }
            val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) throw IllegalStateException("This device does not support the selected recording quality.")
            val bufferSize = (min * 2).coerceAtLeast(sampleRate / 2)
            val recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(bufferSize).build()
            candidateRecorder = recorder
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("Microphone could not be initialised.")

            val canInspectBluetooth = Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            val bluetoothInput = if (canInspectBluetooth) {
                manager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= 33 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
            } else null
            if (bluetoothInput != null && !recorder.setPreferredDevice(bluetoothInput)) {
                Log.w(TAG, "Android rejected the preferred Bluetooth microphone input")
            }

            if (noiseReductionEnabled && NoiseSuppressor.isAvailable()) {
                try {
                    noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                } catch (effectError: Exception) {
                    Log.w(TAG, "Noise reduction is unavailable; recording will continue without it", effectError)
                }
            }
            if (autoLevelEnabled && AutomaticGainControl.isAvailable()) {
                try {
                    automaticGain = AutomaticGainControl.create(recorder.audioSessionId)?.apply { enabled = true }
                } catch (effectError: Exception) {
                    Log.w(TAG, "Automatic voice level is unavailable; recording will continue without it", effectError)
                }
            }
            var track: AudioTrack? = null
            try {
                val outputMin = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (outputMin > 0) {
                    val candidate = AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(outputMin * 2)
                        .setTransferMode(AudioTrack.MODE_STREAM).build()
                    if (candidate.state == AudioTrack.STATE_INITIALIZED) track = candidate
                    else candidate.release()
                }
            } catch (outputError: Exception) {
                Log.w(TAG, "Live monitoring output is unavailable; recording can continue", outputError)
            }
            candidateTrack = track
            if (monitoring && track == null) {
                monitoring = false
                Log.w(TAG, "Live monitoring was requested but no usable audio output is available")
            }
            try {
                track?.setVolume(if (monitoring) monitorVolume else 0f)
            } catch (outputError: Exception) {
                Log.w(TAG, "Could not set live monitoring volume; recording will continue without monitoring", outputError)
                try { track?.release() } catch (_: Exception) {}
                track = null
                candidateTrack = null
                monitoring = false
            }
            capture = recorder
            playback = track
            if (Build.VERSION.SDK_INT < 31 && manager.isBluetoothScoOn) {
                selectLegacyBluetoothInput(manager, recorder)
            }
            pendingPath = pending.absolutePath
            finalPath = path
            startedAt = SystemClock.elapsedRealtime()
            stopping.set(false)
            recorder.startRecording()
            registerBluetoothReconnectListener(manager)
            if (monitoring) {
                try {
                    track?.play()
                } catch (outputError: Exception) {
                    Log.w(TAG, "Could not start live monitoring; recording will continue without monitoring", outputError)
                    try { track?.release() } catch (_: Exception) {}
                    track = null
                    candidateTrack = null
                    playback = null
                    monitoring = false
                }
            }
            writeWavHeader(pending, sampleRate, 0)
            worker = Thread {
                var dataBytes = 0L
                var wavSizeLimitReached = false
                var captureLoopFailed = false
                val buffer = ShortArray((bufferSize / 2).coerceAtLeast(512))
                try {
                    RandomAccessFile(pending, "rw").use { file ->
                        file.seek(44)
                        try {
                            while (!stopping.get()) {
                                val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                                if (count > 0) {
                                    // Classic RIFF/WAV stores chunk sizes in unsigned 32-bit fields.
                                    // Stop cleanly before a long recording can overflow those fields.
                                    val remainingBytes = (MAX_WAV_DATA_BYTES - dataBytes).coerceAtLeast(0L)
                                    val samplesToWrite = minOf(count.toLong(), remainingBytes / 2L).toInt()
                                    if (samplesToWrite == 0) {
                                        wavSizeLimitReached = true
                                        break
                                    }
                                    val bytes = ByteArray(samplesToWrite * 2)
                                    var sum = 0.0
                                    for (i in 0 until samplesToWrite) {
                                        val v = buffer[i].toInt()
                                        sum += v.toDouble() * v
                                        bytes[i*2] = (v and 0xff).toByte()
                                        bytes[i*2+1] = ((v shr 8) and 0xff).toByte()
                                    }
                                    file.write(bytes)
                                    dataBytes += bytes.size
                                    if (monitoring) {
                                        val activeTrack = track
                                        if (activeTrack != null) {
                                            try {
                                                if (activeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) activeTrack.play()
                                                var offset = 0
                                                while (offset < samplesToWrite && monitoring && !stopping.get()) {
                                                    val written = activeTrack.write(buffer, offset, samplesToWrite - offset, AudioTrack.WRITE_BLOCKING)
                                                    if (written <= 0) throw IllegalStateException("Audio output failed ($written).")
                                                    offset += written
                                                }
                                            } catch (monitorError: Exception) {
                                                Log.w(TAG, "Live monitoring stopped after an audio output error; recording continues", monitorError)
                                                monitoring = false
                                                if (playback === activeTrack) playback = null
                                                try { activeTrack.release() } catch (_: Exception) {}
                                                if (!stopping.get()) {
                                                    handler.post {
                                                        if (!stopping.get() && capture === recorder) {
                                                            reportStatus("Live monitoring stopped because audio output failed. Recording continues.", true)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    val rms = sqrt(sum / samplesToWrite).coerceAtLeast(1.0)
                                    val db = (20 * log10(rms / 32768.0)).toInt().coerceIn(-90, 0)
                                    sendBroadcast(Intent(ACTION_LEVEL).setPackage(packageName).putExtra(EXTRA_DB, db))
                                    if (samplesToWrite < count || dataBytes >= MAX_WAV_DATA_BYTES) {
                                        wavSizeLimitReached = true
                                        break
                                    }
                                } else if (count < 0) throw IllegalStateException("Microphone read failed ($count).")
                            }
                        } finally {
                            // Finalise the WAV header even when AudioRecord.read exits with an error.
                            writeWavHeader(file, sampleRate, dataBytes)
                        }
                    }
                } catch (e: Exception) {
                    captureLoopFailed = true
                    Log.e(TAG, "Audio capture loop failed", e)
                    if (!stopping.get()) {
                        handler.post {
                            if (!stopping.get() && capture === recorder) {
                                stopAndSave("Recording stopped: ${e.message ?: "audio capture error"}.")
                            }
                        }
                    }
                }
                if (wavSizeLimitReached && !captureLoopFailed) {
                    handler.post {
                        if (capture === recorder && !stopping.get()) {
                            stopAndSave("WAV size limit reached; recording stopped at the maximum supported size.")
                        }
                    }
                }
            }.also { it.name = "BudListen-AudioCapture"; it.start() }
            handler.removeCallbacks(timer); handler.post(timer)
            recorder.addOnRoutingChangedListener({ routing ->
                if (capture === recorder) reportMicrophoneRoute(routing.routedDevice)
            }, handler)
            reportMicrophoneRoute(recorder.routedDevice)
        } catch (e: Exception) {
            Log.e(TAG, "Could not start audio capture", e)
            if (capture === candidateRecorder && pendingPath == pending.absolutePath) {
                // The capture worker may already be writing. Stop through the normal
                // finalisation path so an initialisation error cannot delete its audio.
                stopAndSave("Recording stopped during startup: ${e.message ?: "audio initialisation error"}.")
                return
            }
            try { if (candidateTrack !== playback) candidateTrack?.release() } catch (_: Exception) {}
            try { if (candidateRecorder !== capture) candidateRecorder?.release() } catch (_: Exception) {}
            if (pendingOwnedByAttempt) pending.delete()
            releaseAudio()
            restoreRouting()
            reportStatus("Recording failed: ${e.message ?: "unknown error"}", false)
            stopForegroundIfNeeded(); stopSelf()
        }
    }

    private fun registerBluetoothReconnectListener(manager: AudioManager) {
        if (Build.VERSION.SDK_INT < 31 || bluetoothReconnectCallback != null) return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
                val recorder = capture ?: return
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
                val bluetoothOutput = manager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= 33 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                } ?: return
                try {
                    val current = manager.communicationDevice
                    if (current?.id != bluetoothOutput.id) {
                        if (!manager.setCommunicationDevice(bluetoothOutput)) {
                            Log.w(TAG, "Android rejected the Bluetooth route after headset reconnection")
                            return
                        }
                        communicationDeviceChanged = true
                    }
                    val bluetoothInput = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            (Build.VERSION.SDK_INT >= 33 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                    }
                    if (bluetoothInput != null && !recorder.setPreferredDevice(bluetoothInput)) {
                        Log.w(TAG, "Android rejected the Bluetooth microphone after headset reconnection")
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Could not restore Bluetooth routing after headset reconnection", error)
                }
            }
        }
        try {
            manager.registerAudioDeviceCallback(callback, handler)
            bluetoothReconnectCallback = callback
        } catch (error: Exception) {
            Log.w(TAG, "Could not monitor Bluetooth headset reconnections", error)
        }
    }

    private fun selectLegacyBluetoothInput(manager: AudioManager, recorder: AudioRecord) {
        if (Build.VERSION.SDK_INT >= 31) return
        val bluetoothInput = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        if (bluetoothInput != null && !recorder.setPreferredDevice(bluetoothInput)) {
            Log.w(TAG, "Android rejected the legacy Bluetooth SCO microphone input")
        }
    }

    private fun reportMicrophoneRoute(device: AudioDeviceInfo?) {
        val route = when {
            device == null -> "Android has not confirmed the active microphone route yet"
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= 33 && device.type == AudioDeviceInfo.TYPE_BLE_HEADSET) -> {
                val name = device.productName?.toString()?.takeIf { it.isNotBlank() }
                if (name == null) "Bluetooth microphone" else "Bluetooth microphone (${name})"
            }
            device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> "phone microphone"
            else -> {
                val name = device.productName?.toString()?.takeIf { it.isNotBlank() }
                if (name == null) "Android-selected microphone" else "${name} microphone"
            }
        }
        microphoneRouteLabel = route
        reportStatus(recordingStatus(), true)
    }

    private fun recordingStatus(): String {
        val seconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000).coerceAtLeast(0)
        val elapsed = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
        val rateLabel = if (Build.VERSION.SDK_INT < 31) "8 kHz legacy Bluetooth-compatible mode" else when (sampleRate) {
            16000 -> "16 kHz"
            24000 -> "24 kHz"
            44100 -> "44.1 kHz"
            else -> "${sampleRate} Hz"
        }
        return "Recording · $elapsed · $rateLabel · $microphoneRouteLabel · Live monitoring ${if (monitoring) "on" else "off"}"
    }

    private fun writeWavHeader(file: File, rate: Int, dataSize: Long) {
        RandomAccessFile(file, "rw").use { writeWavHeader(it, rate, dataSize) }
    }
    private fun writeWavHeader(file: RandomAccessFile, rate: Int, dataSize: Long) {
        file.seek(0)
        file.writeBytes("RIFF"); writeIntLE(file, (36 + dataSize).toInt())
        file.writeBytes("WAVE"); file.writeBytes("fmt "); writeIntLE(file,16)
        writeShortLE(file,1); writeShortLE(file,1); writeIntLE(file,rate)
        writeIntLE(file,rate*2); writeShortLE(file,2); writeShortLE(file,16)
        file.writeBytes("data"); writeIntLE(file,dataSize.toInt())
    }
    private fun writeIntLE(f: RandomAccessFile, v:Int) { f.write(v and 255); f.write((v shr 8) and 255); f.write((v shr 16) and 255); f.write((v shr 24) and 255) }
    private fun writeShortLE(f: RandomAccessFile, v:Int) { f.write(v and 255); f.write((v shr 8) and 255) }

    private fun isFinalizedWav(file: File): Boolean {
        return try {
            RandomAccessFile(file, "r").use { input ->
                if (input.length() <= 44L) return@use false
                val header = ByteArray(44)
                input.readFully(header)
                fun ascii(offset: Int, length: Int) =
                    String(header, offset, length, Charsets.US_ASCII)
                fun unsignedShort(offset: Int): Int =
                    (header[offset].toInt() and 0xff) or
                        ((header[offset + 1].toInt() and 0xff) shl 8)
                fun unsignedInt(offset: Int): Long =
                    (header[offset].toLong() and 0xffL) or
                        ((header[offset + 1].toLong() and 0xffL) shl 8) or
                        ((header[offset + 2].toLong() and 0xffL) shl 16) or
                        ((header[offset + 3].toLong() and 0xffL) shl 24)

                val sampleRate = unsignedInt(24)
                val dataBytes = unsignedInt(40)
                val actualDataBytes = input.length() - 44L
                ascii(0, 4) == "RIFF" && ascii(8, 4) == "WAVE" &&
                    ascii(12, 4) == "fmt " && ascii(36, 4) == "data" &&
                    unsignedInt(4) == 36L + dataBytes &&
                    unsignedInt(16) == 16L && unsignedShort(20) == 1 &&
                    unsignedShort(22) == 1 && sampleRate in listOf(8000L, 16000L, 24000L, 44100L) &&
                    unsignedInt(28) == sampleRate * 2L && unsignedShort(32) == 2 &&
                    unsignedShort(34) == 16 && dataBytes > 0L &&
                    dataBytes == actualDataBytes && dataBytes % 2L == 0L
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not validate the completed WAV file", error)
            false
        }
    }

    private fun stopAndSave(reason: String? = null) {
        if (capture == null) {
            handler.removeCallbacks(finalizationRetry)
            finalizationRetryPosted = false
            reportStatus("No active recording to stop.", false)
            stopForegroundIfNeeded()
            stopSelf()
            return
        }

        if (!stopping.get()) {
            stopping.set(true)
            pendingStopReason = reason
            handler.removeCallbacks(timer)
            try { capture?.stop() } catch (_: Exception) {}
        } else if (pendingStopReason == null && reason != null) {
            pendingStopReason = reason
        }

        val activeWorker = worker
        if (activeWorker != null && activeWorker.isAlive) {
            // Poll asynchronously so a slow disk write never blocks the main looper.
            if (!finalizationRetryPosted) {
                finalizationRetryPosted = true
                reportStatus("Finishing recording…", true)
                handler.postDelayed(finalizationRetry, 50)
            }
            return
        }

        handler.removeCallbacks(finalizationRetry)
        finalizationRetryPosted = false
        val pending = pendingPath?.let { File(it) }
        val destination = finalPath?.let { File(it) }
        val finalReason = pendingStopReason ?: reason
        releaseAudio()
        var saved: File? = null
        if (pending != null && pending.exists() && isFinalizedWav(pending)) {
            val baseDestination = destination
            if (baseDestination != null) {
                // Avoid overwriting an older recording if timestamp-based names collide.
                var target: File = baseDestination
                var suffix = 1
                while (target.exists()) {
                    target = File(
                        baseDestination.parentFile,
                        baseDestination.nameWithoutExtension + "_$suffix." + baseDestination.extension
                    )
                    suffix++
                }
                if (pending.renameTo(target)) {
                    saved = target
                } else {
                    // Keep the completed .wav.pending file. MainActivity's recovery pass can
                    // retry the rename instead of destroying an otherwise valid recording.
                    Log.e(TAG, "Could not move the completed recording into the saved list; retaining it for recovery: $pending")
                }
            } else {
                pending.delete()
            }
        } else {
            // MainActivity can rebuild WAV size fields from a structurally valid pending
            // header. Keep any non-empty capture so a recoverable finalisation error
            // does not immediately destroy audio data.
            val hasAudioPayload = pending?.isFile == true && pending.length() > 44L
            if (hasAudioPayload) {
                Log.e(TAG, "WAV finalisation validation failed; retaining audio for recovery: $pending")
            } else {
                pending?.delete()
            }
        }
        pendingPath = null
        finalPath = null
        pendingStopReason = null
        restoreRouting()
        val retainedForRecovery = pending?.exists() == true
        val completionMessage = when {
            saved != null && finalReason != null -> "$finalReason Recording saved: ${saved.name}"
            saved != null -> "Recording saved: ${saved.name}"
            retainedForRecovery && finalReason != null -> "$finalReason Recording finalisation is pending; audio was retained for recovery."
            retainedForRecovery -> "Recording finalisation is pending; audio was retained for recovery."
            finalReason != null -> "$finalReason Recording could not be saved."
            else -> "Recording could not be saved."
        }
        reportStatus(completionMessage, false)
        stopForegroundIfNeeded()
        stopSelf()
    }
    private fun releaseAudio() {
        // Attempt every release independently: a failed pause or flush must not
        // prevent AudioTrack.release() from returning the output resource.
        val activePlayback = playback
        playback = null
        try { activePlayback?.pause() } catch (error: Exception) {
            Log.w(TAG, "Could not pause live monitoring during cleanup", error)
        }
        try { activePlayback?.flush() } catch (error: Exception) {
            Log.w(TAG, "Could not flush live monitoring during cleanup", error)
        }
        try { activePlayback?.release() } catch (error: Exception) {
            Log.w(TAG, "Could not release live monitoring audio", error)
        }
        try { noiseSuppressor?.release() } catch (error: Exception) {
            Log.w(TAG, "Could not release noise suppression", error)
        }
        try { automaticGain?.release() } catch (error: Exception) {
            Log.w(TAG, "Could not release automatic gain control", error)
        }
        try { capture?.release() } catch (error: Exception) {
            Log.w(TAG, "Could not release microphone capture", error)
        }
        capture = null
        worker = null
        noiseSuppressor = null
        automaticGain = null
    }
    private fun restoreRouting() {
        val manager = audioManager
        bluetoothReconnectCallback?.let { callback ->
            try { manager?.unregisterAudioDeviceCallback(callback) } catch (error: Exception) {
                Log.w(TAG, "Could not unregister the Bluetooth reconnect callback", error)
            }
        }
        bluetoothReconnectCallback = null
        legacyScoReceiver?.let { receiver ->
            try { unregisterReceiver(receiver) } catch (error: Exception) {
                Log.w(TAG, "Could not unregister the legacy Bluetooth SCO receiver", error)
            }
        }
        legacyScoReceiver = null
        if (legacyScoRequested) {
            try {
                manager?.stopBluetoothSco()
                manager?.isBluetoothScoOn = false
            } catch (error: Exception) {
                Log.w(TAG, "Could not stop the legacy Bluetooth SCO route", error)
            }
        }
        legacyScoRequested = false
        try {
            if (Build.VERSION.SDK_INT >= 31 && communicationDeviceChanged) {
                val previous = previousCommunicationDevice
                if (previous != null) manager?.setCommunicationDevice(previous)
                else manager?.clearCommunicationDevice()
            }
            manager?.mode = previousMode
        } catch (error: Exception) {
            Log.w(TAG, "Could not fully restore the previous audio route", error)
        }
        previousCommunicationDevice = null
        communicationDeviceChanged = false
        audioManager = null
    }
    private fun reportStatus(message:String, recording:Boolean) {
        getSharedPreferences(PREFERENCES,Context.MODE_PRIVATE).edit().putString(KEY_STATUS,message).putBoolean(KEY_RECORDING,recording).apply()
        if(foregroundStarted) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID,notification(message))
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS,message).putExtra(EXTRA_IS_RECORDING,recording))
    }
    private fun stopForegroundIfNeeded() { if(foregroundStarted){stopForeground(STOP_FOREGROUND_REMOVE);foregroundStarted=false} }
    private fun createChannel() { if(Build.VERSION.SDK_INT>=26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL_ID,"BudListen recording",NotificationManager.IMPORTANCE_LOW)) }
    private fun notification(message:String):Notification {
        val stop=PendingIntent.getService(this,STOP_REQUEST_CODE,Intent(this,MonitorService::class.java).setAction(ACTION_STOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this,CHANNEL_ID).setContentTitle("BudListen").setContentText(message).setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).addAction(android.R.drawable.ic_media_pause,"Stop",stop).build()
    }
    override fun onDestroy() {
        if(capture!=null) stopAndSave("Recording ended because the service closed.")
        else { releaseAudio(); restoreRouting() }
        super.onDestroy()
    }
    override fun onBind(intent:Intent?):IBinder?=null

    companion object {
        const val ACTION_START="com.example.babylisten.START_RECORDING"
        const val ACTION_STOP="com.example.babylisten.STOP_RECORDING"
        const val ACTION_STATUS="com.example.babylisten.RECORDING_STATUS"
        const val ACTION_QUERY="com.example.babylisten.QUERY_RECORDING_STATUS"
        const val ACTION_LEVEL="com.example.babylisten.INPUT_LEVEL"
        const val ACTION_SET_MONITOR="com.example.babylisten.SET_MONITOR"
        const val EXTRA_OUTPUT="output_path"
        const val EXTRA_QUALITY="recording_quality"
        const val EXTRA_STATUS="status_message"
        const val EXTRA_IS_RECORDING="is_recording"
        const val EXTRA_LIVE_MONITOR="live_monitor"
        const val EXTRA_MONITOR_VOLUME="monitor_volume"
        const val EXTRA_NOISE_REDUCTION="noise_reduction"
        const val EXTRA_AUTO_LEVEL="automatic_voice_level"
        const val EXTRA_DB="input_db"
        const val PREFERENCES="babylisten_state"
        const val KEY_STATUS="status"
        const val KEY_RECORDING="recording"
        // Maximum even-sized PCM payload that keeps both RIFF size fields within uint32.
        private const val MAX_WAV_DATA_BYTES = 4_294_967_258L
        private const val TAG="BudListen"
        private const val CHANNEL_ID="budlisten_recording"
        private const val NOTIFICATION_ID=7
        private const val STOP_REQUEST_CODE=8
    }
}
