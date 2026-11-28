package com.example.babylisten

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class MonitorService : Service() {
    private val running = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var worker: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        startForeground(7, notification("Microphone test active"))
        if (running.compareAndSet(false, true)) startCapture()
        return START_NOT_STICKY
    }

    private fun startCapture() {
        worker = thread(name = "BabyListenCapture") {
            try {
                val rate = 16000
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) throw IllegalStateException("Unsupported audio configuration")

                val audioRecord = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                    .setBufferSizeInBytes(min * 2)
                    .build()

                recorder = audioRecord
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                val btInput = audioManager.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

                if (btInput != null) {
                    audioRecord.preferredDevice = btInput
                    updateNotification("Bluetooth microphone selected; testing input")
                } else {
                    updateNotification("No Bluetooth mic detected; phone mic may be selected")
                }

                audioRecord.startRecording()
                val buffer = ShortArray(min / 2)
                while (running.get()) {
                    val count = audioRecord.read(buffer, 0, buffer.size)
                    if (count > 0) {
                        var peak = 0
                        for (i in 0 until count) {
                            val value = kotlin.math.abs(buffer[i].toInt())
                            if (value > peak) peak = value
                        }
                        updateNotification("Mic active • input peak $peak")
                    } else if (count < 0) {
                        updateNotification("Audio input error: $count")
                        break
                    }
                }
                audioRecord.stop()
                audioRecord.release()
                recorder = null
            } catch (error: Throwable) {
                Log.e("BabyListen", "Capture failed", error)
                updateNotification("Microphone test failed: ${error.message ?: "unknown error"}")
            } finally {
                running.set(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(
                "babylisten_mic", "BabyListen microphone", NotificationManager.IMPORTANCE_LOW
            ))
        }
    }

    private fun notification(message: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "babylisten_mic")
            else Notification.Builder(this)
        return builder.setContentTitle("BabyListen")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(7, notification(message))
    }

    override fun onDestroy() {
        running.set(false)
        try { recorder?.stop() } catch (_: Exception) {}
        recorder?.release()
        recorder = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
