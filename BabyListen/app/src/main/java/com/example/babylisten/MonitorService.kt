package com.example.babylisten

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.content.pm.PackageManager
import android.util.Log
import java.io.File

class MonitorService : Service() {
    private var recorder: MediaRecorder? = null
    private var outputPath: String? = null
    private var finalOutputPath: String? = null
    private var audioManager: AudioManager? = null
    private var previousAudioMode: Int? = null
    private var communicationDeviceSelected = false
    private var bluetoothInputSelectionNote: String? = null
    private var foregroundStarted = false
    private var recordingStartedAtElapsedMs = 0L
    private var recordingStatusBase = "Recording"
    private val elapsedHandler = Handler(Looper.getMainLooper())
    private val elapsedUpdateRunnable = object : Runnable {
        override fun run() {
            if (recorder == null || recordingStartedAtElapsedMs == 0L) return
            reportRecordingStatus()
            elapsedHandler.postDelayed(this, 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        when (intent?.action) {
            ACTION_START -> {
                if (recorder != null) {
                    reportStatus("A recording is already running.", true)
                    return START_NOT_STICKY
                }
                val path = intent.getStringExtra(EXTRA_OUTPUT)
                if (path.isNullOrBlank()) {
                    reportStatus("Recording could not start: no output file was provided.", false)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID, notification("Preparing recording…"))
                foregroundStarted = true
                reportStatus("Preparing recording…", false)
                startRecording(path, intent)
            }
            ACTION_STOP -> stopAndSave()
            ACTION_QUERY -> {
                if (recorder != null) {
                    reportRecordingStatus()
                } else {
                    cleanupOrphanedPendingFiles()
                    reportStatus("Ready. No recording is running.", false)
                    stopSelf(startId)
                }
            }
            else -> if (recorder == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startRecording(path: String, intent: Intent) {
        var candidate: MediaRecorder? = null
        val pendingFile = File("$path.pending")
        try {
            File(path).parentFile?.mkdirs()
            if (pendingFile.exists() && !pendingFile.delete()) {
                throw IllegalStateException("Couldn't clear an incomplete recording file.")
            }
            val manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = manager
            val preferredBluetoothInput = prepareBluetoothRouting(manager)

            candidate = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            candidate.setAudioSource(MediaRecorder.AudioSource.MIC)
            candidate.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            candidate.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            val quality = intent.getIntExtra(EXTRA_QUALITY, 1).coerceIn(0, 2)
            val sampleRate = when (quality) {
                0 -> 16000
                1 -> 24000
                else -> 44100
            }
            val bitRate = when (quality) {
                0 -> 64000
                1 -> 96000
                else -> 128000
            }
            candidate.setAudioEncodingBitRate(bitRate)
            candidate.setAudioSamplingRate(sampleRate)
            candidate.setOutputFile(pendingFile.absolutePath)
            if (preferredBluetoothInput != null) {
                if (!candidate.setPreferredDevice(preferredBluetoothInput)) {
                    bluetoothInputSelectionNote = "Android rejected the preferred Bluetooth microphone input."
                    Log.w(TAG, bluetoothInputSelectionNote ?: "Bluetooth microphone routing warning")
                } else {
                    Log.i(TAG, "Requested Bluetooth microphone input: ${preferredBluetoothInput.productName}")
                }
            }

            candidate.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "MediaRecorder error: what=$what extra=$extra")
                if (recorder != null) {
                    stopAndSave("Recording stopped because the recorder reported an error.")
                }
            }
            candidate.prepare()
            candidate.start()
            recorder = candidate
            outputPath = pendingFile.absolutePath
            finalOutputPath = path
            recordingStartedAtElapsedMs = SystemClock.elapsedRealtime()
            recordingStatusBase = "Recording"
            elapsedHandler.removeCallbacks(elapsedUpdateRunnable)
            elapsedHandler.postDelayed(elapsedUpdateRunnable, 1000L)

            candidate.addOnRoutingChangedListener(
                { routing -> updateRouteStatus(routing.routedDevice) },
                Handler(Looper.getMainLooper())
            )
            updateRouteStatus(candidate.routedDevice)
        } catch (error: Exception) {
            Log.e(TAG, "Recording failed", error)
            try {
                candidate?.release()
            } catch (releaseError: Exception) {
                Log.w(TAG, "Could not release failed recorder", releaseError)
            }
            recorder = null
            outputPath = null
            finalOutputPath = null
            pendingFile.delete()
            clearRecordingTimer()
            releaseBluetoothRouting()
            reportStatus("Recording failed: ${error.message ?: "unknown error"}", false)
            stopForegroundIfNeeded()
            stopSelf()
        }
    }

    private fun prepareBluetoothRouting(manager: AudioManager): AudioDeviceInfo? {
        bluetoothInputSelectionNote = null

        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            bluetoothInputSelectionNote = "Bluetooth permission is missing; Android will use its default microphone."
            Log.w(TAG, bluetoothInputSelectionNote ?: "Bluetooth microphone routing warning")
            return null
        }

        previousAudioMode = manager.mode
        if (Build.VERSION.SDK_INT >= 31) {
            val communicationDevice = manager.availableCommunicationDevices
                .firstOrNull { isBluetoothAudioDevice(it) }
            if (communicationDevice != null) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                communicationDeviceSelected = manager.setCommunicationDevice(communicationDevice)
                if (communicationDeviceSelected) {
                    Log.i(TAG, "Requested Bluetooth communication route: ${communicationDevice.productName}")
                } else {
                    Log.w(TAG, "Android rejected the Bluetooth communication route")
                    previousAudioMode?.let { manager.mode = it }
                    previousAudioMode = null
                }
            }
        }

        val bluetoothInputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { isBluetoothAudioDevice(it) }
        if (bluetoothInputs.isEmpty()) {
            bluetoothInputSelectionNote = "Android has not exposed a Bluetooth microphone input; the phone microphone may be used."
            return null
        }

        val explicitlyRight = bluetoothInputs.firstOrNull { isRightEarbud(it) }
        if (explicitlyRight != null) return explicitlyRight

        if (bluetoothInputs.size == 1) {
            bluetoothInputSelectionNote =
                "One Bluetooth microphone is available, but Android does not identify it as the right earbud."
            return bluetoothInputs.first()
        }

        bluetoothInputSelectionNote =
            "Android exposes multiple Bluetooth microphone inputs but does not label one as the right earbud. No side was guessed."
        Log.w(TAG, bluetoothInputSelectionNote ?: "Bluetooth microphone routing warning")
        return null
    }

    private fun isRightEarbud(device: AudioDeviceInfo): Boolean {
        return device.productName?.toString()?.contains("right", ignoreCase = true) == true
    }

    private fun isBluetoothAudioDevice(device: AudioDeviceInfo): Boolean {
        if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
        return Build.VERSION.SDK_INT >= 33 && device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }

    private fun updateRouteStatus(device: AudioDeviceInfo?) {
        val routeMessage = when {
            device != null && isBluetoothAudioDevice(device) -> {
                val name = device.productName?.toString()?.takeIf { it.isNotBlank() }
                when {
                    isRightEarbud(device) -> "Recording from the right-earbud microphone${name?.let { " ($it)" } ?: ""}."
                    name != null -> "Recording from Bluetooth microphone ($name). Android does not identify this as the right earbud."
                    else -> "Recording from Bluetooth microphone. Android does not identify its left/right side."
                }
            }
            device == null && communicationDeviceSelected ->
                bluetoothInputSelectionNote ?: "Recording started. Android has not confirmed the Bluetooth microphone route yet."
            device == null ->
                bluetoothInputSelectionNote ?: "Recording started. Android has not reported the active microphone route."
            device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ->
                "Recording from the phone microphone. The Bluetooth microphone is not active."
            else -> "Recording from the microphone selected by Android."
        }
        recordingStatusBase = routeMessage
        reportRecordingStatus()
    }

    private fun reportRecordingStatus() {
        val elapsed = if (recordingStartedAtElapsedMs == 0L) 0L
        else (SystemClock.elapsedRealtime() - recordingStartedAtElapsedMs).coerceAtLeast(0L)
        val totalSeconds = elapsed / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        val time = if (hours > 0L) String.format("%d:%02d:%02d", hours, minutes, seconds)
        else String.format("%02d:%02d", minutes, seconds)
        reportStatus("$recordingStatusBase · $time", true)
    }

    private fun clearRecordingTimer() {
        elapsedHandler.removeCallbacks(elapsedUpdateRunnable)
        recordingStartedAtElapsedMs = 0L
        recordingStatusBase = "Recording"
    }

    private fun cleanupOrphanedPendingFiles() {
        File(filesDir, "recordings").listFiles()
            ?.filter { it.isFile && it.name.endsWith(".m4a.pending", ignoreCase = true) }
            ?.forEach { pending ->
                if (!pending.delete()) Log.w(TAG, "Could not remove incomplete recording ${pending.name}")
            }
    }

    private fun stopAndSave(reason: String? = null) {
        val active = recorder
        val path = outputPath
        val finalPath = finalOutputPath
        recorder = null
        outputPath = null
        finalOutputPath = null
        clearRecordingTimer()

        if (active == null) {
            reportStatus("No active recording to stop.", false)
            releaseBluetoothRouting()
            stopForegroundIfNeeded()
            stopSelf()
            return
        }

        var savedFile: File? = null
        try {
            active.stop()
            val pending = path?.let { File(it) }
            val destination = finalPath?.let { File(it) }
            if (pending != null && pending.exists() && pending.length() > 0L &&
                destination != null && !destination.exists() && pending.renameTo(destination)) {
                savedFile = destination
            } else {
                pending?.delete()
            }
        } catch (error: Exception) {
            Log.e(TAG, "Could not finalise recording", error)
            path?.let { File(it).delete() }
        } finally {
            try {
                active.release()
            } catch (error: Exception) {
                Log.w(TAG, "Could not release recorder", error)
            }
            releaseBluetoothRouting()
        }

        val message = when {
            savedFile != null && reason != null -> "$reason Saved as ${savedFile.name}."
            reason != null -> reason
            savedFile != null -> "Recording saved: ${savedFile.name}"
            else -> "Recording was too short or could not be saved."
        }
        reportStatus(message, false)
        stopForegroundIfNeeded()
        stopSelf()
    }

    private fun releaseBluetoothRouting() {
        val manager = audioManager
        if (manager != null) {
            try {
                if (Build.VERSION.SDK_INT >= 31 && communicationDeviceSelected) {
                    manager.clearCommunicationDevice()
                }
                previousAudioMode?.let { manager.mode = it }
            } catch (error: Exception) {
                Log.w(TAG, "Could not restore the previous audio route", error)
            }
        }
        communicationDeviceSelected = false
        previousAudioMode = null
        audioManager = null
    }

    private fun reportStatus(message: String, isRecording: Boolean) {
        getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(KEY_STATUS, message)
            .putBoolean(KEY_RECORDING, isRecording)
            .apply()

        if (foregroundStarted) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification(message))
        }

        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_STATUS, message)
                .putExtra(EXTRA_IS_RECORDING, isRecording)
        )
    }

    private fun stopForegroundIfNeeded() {
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "BudListen recording",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun notification(message: String): Notification {
        val stopIntent = Intent(this, MonitorService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("BudListen")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .build()
    }

    override fun onDestroy() {
        clearRecordingTimer()
        val active = recorder
        val path = outputPath
        val finalPath = finalOutputPath
        recorder = null
        outputPath = null
        finalOutputPath = null
        if (active != null) {
            var saved = false
            try {
                active.stop()
                val pending = path?.let { File(it) }
                val destination = finalPath?.let { File(it) }
                saved = pending != null && pending.exists() && pending.length() > 0L &&
                    destination != null && !destination.exists() && pending.renameTo(destination)
                if (!saved) pending?.delete()
            } catch (error: Exception) {
                Log.e(TAG, "Recording was interrupted before it could be finalised", error)
                path?.let { File(it).delete() }
            } finally {
                try {
                    active.release()
                } catch (error: Exception) {
                    Log.w(TAG, "Could not release recorder during service shutdown", error)
                }
                releaseBluetoothRouting()
            }
            reportStatus(
                if (saved) "Recording saved after the service stopped: ${File(finalPath!!).name}"
                else "Recording was interrupted and could not be saved.",
                false
            )
        } else {
            releaseBluetoothRouting()
        }
        foregroundStarted = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.example.babylisten.START_RECORDING"
        const val ACTION_STOP = "com.example.babylisten.STOP_RECORDING"
        const val ACTION_STATUS = "com.example.babylisten.RECORDING_STATUS"
        const val ACTION_QUERY = "com.example.babylisten.QUERY_RECORDING_STATUS"
        const val EXTRA_OUTPUT = "output_path"
        const val EXTRA_QUALITY = "recording_quality"
        const val EXTRA_STATUS = "status_message"
        const val EXTRA_IS_RECORDING = "is_recording"
        const val PREFERENCES = "babylisten_state"
        const val KEY_STATUS = "status"
        const val KEY_RECORDING = "recording"
        private const val TAG = "BudListen"
        private const val CHANNEL_ID = "budlisten_recording"
        private const val NOTIFICATION_ID = 7
        private const val STOP_REQUEST_CODE = 8
    }
}
