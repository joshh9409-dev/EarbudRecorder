package com.example.babylisten

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.io.File

class MonitorService : Service() {
    private var recorder: MediaRecorder? = null
    private var outputPath: String? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        when (intent?.action) {
            ACTION_STOP -> stopAndSave()
            ACTION_START -> {
                val path = intent.getStringExtra(EXTRA_OUTPUT)
                if (path.isNullOrBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID, notification("Preparing recording…"))
                startRecording(path)
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(path: String) {
        if (recorder != null) return
        try {
            File(path).parentFile?.mkdirs()
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val bluetoothMic = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

            val mediaRecorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mediaRecorder.setAudioEncodingBitRate(128000)
            mediaRecorder.setAudioSamplingRate(44100)
            mediaRecorder.setOutputFile(path)
            if (bluetoothMic != null) {
                mediaRecorder.setPreferredDevice(bluetoothMic)
            }
            mediaRecorder.prepare()
            mediaRecorder.start()
            recorder = mediaRecorder
            outputPath = path
            updateNotification(if (bluetoothMic != null) "Recording using Bluetooth microphone" else "Recording; Android selected the microphone")
        } catch (error: Exception) {
            Log.e("BabyListen", "Recording failed", error)
            try { recorder?.release() } catch (_: Exception) {}
            recorder = null
            outputPath?.let { File(it).delete() }
            outputPath = null
            updateNotification("Recording failed: ${error.message ?: "unknown error"}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopAndSave() {
        val active = recorder
        recorder = null
        try {
            active?.stop()
            active?.release()
            val file = outputPath?.let { File(it) }
            updateNotification(if (file != null && file.exists() && file.length() > 0) "Recording saved" else "No recording was saved")
        } catch (error: Exception) {
            Log.e("BabyListen", "Could not finalise recording", error)
            outputPath?.let { File(it).delete() }
            updateNotification("Recording was too short or could not be saved")
        } finally {
            outputPath = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "BabyListen recording", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(message: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setContentTitle("BabyListen").setContentText(message)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(message))
    }

    override fun onDestroy() {
        try { recorder?.stop() } catch (_: Exception) {}
        recorder?.release()
        recorder = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.example.babylisten.START_RECORDING"
        const val ACTION_STOP = "com.example.babylisten.STOP_RECORDING"
        const val EXTRA_OUTPUT = "output_path"
        private const val CHANNEL_ID = "babylisten_recording"
        private const val NOTIFICATION_ID = 7
    }
}
