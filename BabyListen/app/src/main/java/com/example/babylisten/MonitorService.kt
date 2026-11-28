package com.example.babylisten

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.NoiseSuppressor
import android.media.audiofx.AutomaticGainControl
import android.os.*
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt

class MonitorService : Service() {
    private var capture: AudioRecord? = null
    private var playback: AudioTrack? = null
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
    private var foregroundStarted = false
    private val handler = Handler(Looper.getMainLooper())
    private val timer = object : Runnable {
        override fun run() {
            if (capture != null) {
                val seconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000).coerceAtLeast(0)
                reportStatus("Recording · ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}", true)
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
                startForeground(NOTIFICATION_ID, notification("Preparing recording…"))
                foregroundStarted = true
                monitoring = intent.getBooleanExtra(EXTRA_LIVE_MONITOR, false)
                monitorVolume = intent.getIntExtra(EXTRA_MONITOR_VOLUME, 65).coerceIn(0,100) / 100f
                sampleRate = when(intent.getIntExtra(EXTRA_QUALITY,1).coerceIn(0,2)) { 0 -> 16000; 1 -> 24000; else -> 44100 }
                noiseReductionEnabled = intent.getBooleanExtra(EXTRA_NOISE_REDUCTION, true)
                autoLevelEnabled = intent.getBooleanExtra(EXTRA_AUTO_LEVEL, false)
                beginCapture(path)
            }
            ACTION_STOP -> stopAndSave()
            ACTION_QUERY -> if (capture != null) reportStatus("Recording is active.", true) else {
                reportStatus("Ready. No recording is running.", false); stopSelf(startId)
            }
            ACTION_SET_MONITOR -> {
                monitoring = intent.getBooleanExtra(EXTRA_LIVE_MONITOR, false)
                monitorVolume = intent.getIntExtra(EXTRA_MONITOR_VOLUME, (monitorVolume*100).toInt()).coerceIn(0,100)/100f
                playback?.setVolume(if (monitoring) monitorVolume else 0f)
                reportStatus(if (monitoring) "Live monitoring enabled." else "Live monitoring off. Recording continues.", capture != null)
            }
        }
        return START_NOT_STICKY
    }

    private fun beginCapture(path: String) {
        val pending = File("$path.pending")
        try {
            File(path).parentFile?.mkdirs()
            if (pending.exists()) pending.delete()
            val manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = manager
            previousMode = manager.mode
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                val device = manager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= 33 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
                if (device != null) manager.setCommunicationDevice(device)
            }
            val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) throw IllegalStateException("This device does not support the selected recording quality.")
            val bufferSize = (min * 2).coerceAtLeast(sampleRate / 2)
            val recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(bufferSize).build()
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("Microphone could not be initialised.")
            if (noiseReductionEnabled && NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            }
            if (autoLevelEnabled && AutomaticGainControl.isAvailable()) {
                automaticGain = AutomaticGainControl.create(recorder.audioSessionId)?.apply { enabled = true }
            }
            val outputMin = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes((outputMin.coerceAtLeast(1024) * 2))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            if (track.state != AudioTrack.STATE_INITIALIZED) throw IllegalStateException("Audio output could not be initialised.")
            track.setVolume(if (monitoring) monitorVolume else 0f)
            capture = recorder
            playback = track
            pendingPath = pending.absolutePath
            finalPath = path
            startedAt = SystemClock.elapsedRealtime()
            stopping.set(false)
            recorder.startRecording()
            if (monitoring) track.play()
            writeWavHeader(pending, sampleRate, 0)
            worker = Thread {
                var dataBytes = 0L
                val buffer = ShortArray((bufferSize / 2).coerceAtLeast(512))
                try {
                    RandomAccessFile(pending, "rw").use { file ->
                        file.seek(44)
                        while (!stopping.get()) {
                            val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                            if (count > 0) {
                                val bytes = ByteArray(count * 2)
                                var sum = 0.0
                                for (i in 0 until count) {
                                    val v = buffer[i].toInt()
                                    sum += v.toDouble() * v
                                    bytes[i*2] = (v and 0xff).toByte()
                                    bytes[i*2+1] = ((v shr 8) and 0xff).toByte()
                                }
                                file.write(bytes)
                                dataBytes += bytes.size
                                if (monitoring) {
                                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                                    track.write(buffer, 0, count, AudioTrack.WRITE_BLOCKING)
                                }
                                val rms = sqrt(sum / count).coerceAtLeast(1.0)
                                val db = (20 * log10(rms / 32768.0)).toInt().coerceIn(-90, 0)
                                sendBroadcast(Intent(ACTION_LEVEL).setPackage(packageName).putExtra(EXTRA_DB, db))
                            } else if (count < 0) throw IllegalStateException("Microphone read failed ($count).")
                        }
                        writeWavHeader(file, sampleRate, dataBytes)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Audio capture loop failed", e)
                    handler.post { stopAndSave("Recording stopped: ${e.message ?: "audio capture error"}.") }
                }
            }.also { it.name = "BudListen-AudioCapture"; it.start() }
            handler.removeCallbacks(timer); handler.post(timer)
            val routed = if (Build.VERSION.SDK_INT >= 23) recorder.routedDevice?.productName?.toString() else null
            reportStatus("Recording from ${routed ?: "Android-selected microphone"} · Live monitoring ${if (monitoring) "on" else "off"}", true)
        } catch (e: Exception) {
            Log.e(TAG, "Could not start audio capture", e)
            pending.delete()
            releaseAudio()
            restoreRouting()
            reportStatus("Recording failed: ${e.message ?: "unknown error"}", false)
            stopForegroundIfNeeded(); stopSelf()
        }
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

    private fun stopAndSave(reason:String?=null) {
        if (capture == null) { reportStatus("No active recording to stop.",false); stopForegroundIfNeeded(); stopSelf(); return }
        stopping.set(true)
        try { capture?.stop() } catch (_:Exception) {}
        try { worker?.join(1800) } catch (_:InterruptedException) { Thread.currentThread().interrupt() }
        val pending = pendingPath?.let { File(it) }
        val destination = finalPath?.let { File(it) }
        releaseAudio()
        var saved:File?=null
        if (pending != null && destination != null && pending.exists() && pending.length()>44 && !destination.exists()) {
            if (pending.renameTo(destination)) saved=destination else pending.delete()
        } else pending?.delete()
        pendingPath=null; finalPath=null
        handler.removeCallbacks(timer)
        restoreRouting()
        reportStatus(reason ?: if(saved!=null) "Recording saved: ${saved.name}" else "Recording could not be saved.",false)
        stopForegroundIfNeeded(); stopSelf()
    }
    private fun releaseAudio() {
        try { playback?.pause(); playback?.flush(); playback?.release() } catch (_:Exception) {}
        try { noiseSuppressor?.release() } catch (_:Exception) {}
        try { automaticGain?.release() } catch (_:Exception) {}
        try { capture?.release() } catch (_:Exception) {}
        playback=null; capture=null; worker=null; noiseSuppressor=null; automaticGain=null
    }
    private fun restoreRouting() {
        val manager=audioManager
        try {
            if (Build.VERSION.SDK_INT>=31) manager?.clearCommunicationDevice()
            manager?.mode=previousMode
        } catch (_:Exception) {}
        audioManager=null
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
        if(capture!=null) stopAndSave("Recording saved when the service closed.")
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
        private const val TAG="BudListen"
        private const val CHANNEL_ID="budlisten_recording"
        private const val NOTIFICATION_ID=7
        private const val STOP_REQUEST_CODE=8
    }
}
