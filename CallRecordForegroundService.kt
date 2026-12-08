package com.callrecordlab.poc

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AudioSourceOption(val label: String, val urduHint: String, val sourceConstant: Int) {
    VOICE_RECOGNITION(
        label = "VOICE_RECOGNITION",
        urduHint = "تجویز کردہ — ایکسیسبلٹی سروس کے ساتھ",
        sourceConstant = MediaRecorder.AudioSource.VOICE_RECOGNITION
    ),
    VOICE_COMMUNICATION(
        label = "VOICE_COMMUNICATION",
        urduHint = "وائی پی اور کمیونیکیشن آڈیو ٹیسٹ",
        sourceConstant = MediaRecorder.AudioSource.VOICE_COMMUNICATION
    ),
    MIC(
        label = "MIC",
        urduHint = "صرف معیاری مائیکروفون ان پٹ",
        sourceConstant = MediaRecorder.AudioSource.MIC
    ),
    VOICE_CALL(
        label = "VOICE_CALL",
        urduHint = "براہِ راست ہارڈویئر ٹیسٹ (سسٹم پرمیشن چیک)",
        sourceConstant = MediaRecorder.AudioSource.VOICE_CALL
    )
}

data class SavedRecordingItem(
    val file: File,
    val fileName: String,
    val audioSourceUsed: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val lastModified: Long
)

object CallRecordStateStore {
    private val _selectedSource = MutableStateFlow(AudioSourceOption.VOICE_RECOGNITION)
    val selectedSource: StateFlow<AudioSourceOption> = _selectedSource

    private val _autoRecordOnCall = MutableStateFlow(false)
    val autoRecordOnCall: StateFlow<Boolean> = _autoRecordOnCall

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording

    private val _currentAmplitude = MutableStateFlow(0)
    val currentAmplitude: StateFlow<Int> = _currentAmplitude

    private val _elapsedSeconds = MutableStateFlow(0L)
    val elapsedSeconds: StateFlow<Long> = _elapsedSeconds

    private val _diagnosticLogs = MutableStateFlow(
        listOf(
            "[READY] Call Record Lab initialized on ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT}).",
            "[INFO] Storage target: Music/CallRecordTests/*.m4a (MPEG_4 + AAC, 44.1kHz, 128kbps)."
        )
    )
    val diagnosticLogs: StateFlow<List<String>> = _diagnosticLogs

    private val _recordings = MutableStateFlow<List<SavedRecordingItem>>(emptyList())
    val recordings: StateFlow<List<SavedRecordingItem>> = _recordings

    fun setSelectedSource(option: AudioSourceOption) {
        _selectedSource.value = option
        appendLog("Selected AudioSource: ${option.label} (const=${option.sourceConstant})")
    }

    fun setAutoRecord(enabled: Boolean) {
        _autoRecordOnCall.value = enabled
        appendLog("Auto-Record on Phone Call set to: ${if (enabled) "ENABLED" else "DISABLED"}")
    }

    fun updateRecordingState(recording: Boolean, amplitude: Int = 0, seconds: Long = 0L) {
        _isRecording.value = recording
        _currentAmplitude.value = amplitude
        _elapsedSeconds.value = seconds
    }

    fun appendLog(message: String) {
        val timestamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "[$timestamp] $message"
        _diagnosticLogs.value = (_diagnosticLogs.value + entry).takeLast(40)
    }

    fun refreshRecordings(context: Context) {
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "CallRecordTests")
        if (!dir.exists()) {
            _recordings.value = emptyList()
            return
        }
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".m4a") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        val items = files.map { file ->
            val durationMs = try {
                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(file.absolutePath)
                val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                retriever.release()
                durStr?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
                0L
            }
            val sourceTag = extractAudioSourceFromName(file.name)
            SavedRecordingItem(
                file = file,
                fileName = file.name,
                audioSourceUsed = sourceTag,
                durationMs = durationMs,
                sizeBytes = file.length(),
                lastModified = file.lastModified()
            )
        }
        _recordings.value = items
    }

    private fun extractAudioSourceFromName(name: String): String {
        for (option in AudioSourceOption.entries) {
            if (name.contains(option.label)) return option.label
        }
        return "UNKNOWN"
    }
}

class CallRecordForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mediaRecorder: MediaRecorder? = null
    private var activeOutputFile: File? = null
    private var meterJob: Job? = null

    private var telephonyManager: TelephonyManager? = null
    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneListener: PhoneStateListener? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        registerCallStateObserver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_MANUAL -> {
                promoteToForeground("Manual recording test in progress...")
                startRecordingSession(triggerReason = "MANUAL")
            }
            ACTION_STOP_MANUAL -> {
                stopRecordingSession(reason = "MANUAL_STOP")
                if (!CallRecordStateStore.autoRecordOnCall.value) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_UPDATE_AUTO_MONITOR -> {
                if (CallRecordStateStore.autoRecordOnCall.value) {
                    promoteToForeground("Auto-Record standby: monitoring CALL_STATE_OFFHOOK")
                } else if (!CallRecordStateStore.isRecording.value) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private fun promoteToForeground(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startRecordingSession(triggerReason: String) {
        if (CallRecordStateStore.isRecording.value) {
            CallRecordStateStore.appendLog("Ignored start ($triggerReason): session already active.")
            return
        }

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPerm) {
            CallRecordStateStore.appendLog("ERROR: RECORD_AUDIO permission not granted.")
            return
        }

        val sourceOption = CallRecordStateStore.selectedSource.value
        val outputDir = File(getExternalFilesDir(Environment.DIRECTORY_MUSIC), "CallRecordTests")
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            CallRecordStateStore.appendLog("ERROR: Failed to create directory ${outputDir.absolutePath}")
            return
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outputFile = File(outputDir, "Test_${sourceOption.label}_$timestamp.m4a")
        activeOutputFile = outputFile

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            recorder.setAudioSource(sourceOption.sourceConstant)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioSamplingRate(44100)
            recorder.setAudioEncodingBitRate(128000)
            recorder.setOutputFile(outputFile.absolutePath)

            recorder.prepare()
            recorder.start()

            mediaRecorder = recorder
            CallRecordStateStore.updateRecordingState(recording = true, amplitude = 0, seconds = 0L)
            CallRecordStateStore.appendLog(
                "Started with ${sourceOption.label} ($triggerReason) -> ${outputFile.name}"
            )
            startAmplitudeAndTimerLoop()
        } catch (secEx: SecurityException) {
            safelyReleaseRecorder(recorder, outputFile)
            CallRecordStateStore.appendLog(
                "${sourceOption.label} blocked by OS: SecurityException: ${secEx.message ?: "CAPTURE_AUDIO_OUTPUT denied"}"
            )
        } catch (runtimeEx: RuntimeException) {
            safelyReleaseRecorder(recorder, outputFile)
            CallRecordStateStore.appendLog(
                "${sourceOption.label} start failed: ${runtimeEx.javaClass.simpleName}: ${runtimeEx.message ?: "Hardware stream rejected"}"
            )
        } catch (ex: Exception) {
            safelyReleaseRecorder(recorder, outputFile)
            CallRecordStateStore.appendLog(
                "${sourceOption.label} exception: ${ex.javaClass.simpleName}: ${ex.message}"
            )
        }
    }

    private fun startAmplitudeAndTimerLoop() {
        meterJob?.cancel()
        val startTimeMs = System.currentTimeMillis()
        meterJob = serviceScope.launch {
            var zeroWarningLogged = false
            while (isActive && CallRecordStateStore.isRecording.value) {
                val amp = try {
                    mediaRecorder?.maxAmplitude ?: 0
                } catch (_: Exception) {
                    0
                }
                val elapsedSec = (System.currentTimeMillis() - startTimeMs) / 1000L
                CallRecordStateStore.updateRecordingState(
                    recording = true,
                    amplitude = amp,
                    seconds = elapsedSec
                )
                if (elapsedSec >= 4L && amp == 0 && !zeroWarningLogged) {
                    zeroWarningLogged = true
                    CallRecordStateStore.appendLog(
                        "WARN: maxAmplitude is 0 after 4s — MagicOS may be muting stream."
                    )
                }
                delay(150L)
            }
        }
    }

    private fun stopRecordingSession(reason: String) {
        meterJob?.cancel()
        meterJob = null

        val recorder = mediaRecorder
        mediaRecorder = null

        if (recorder != null) {
            try {
                recorder.stop()
                CallRecordStateStore.appendLog(
                    "Saved ${activeOutputFile?.name ?: "file"} ($reason)."
                )
            } catch (ex: Exception) {
                CallRecordStateStore.appendLog(
                    "Stop exception ($reason): ${ex.javaClass.simpleName}: ${ex.message}"
                )
                activeOutputFile?.let { if (it.exists() && it.length() == 0L) it.delete() }
            } finally {
                try {
                    recorder.reset()
                    recorder.release()
                } catch (_: Exception) {
                }
            }
        }

        CallRecordStateStore.updateRecordingState(recording = false, amplitude = 0, seconds = 0L)
        CallRecordStateStore.refreshRecordings(this)
    }

    private fun safelyReleaseRecorder(recorder: MediaRecorder, outputFile: File) {
        try {
            recorder.reset()
            recorder.release()
        } catch (_: Exception) {
        }
        if (outputFile.exists()) {
            outputFile.delete()
        }
        CallRecordStateStore.updateRecordingState(recording = false, amplitude = 0, seconds = 0L)
    }

    private fun registerCallStateObserver() {
        val hasPhonePerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhonePerm) return

        val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        telephonyManager = tm

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleCallStateChanged(state)
                }
            }
            telephonyCallback = callback
            tm.registerTelephonyCallback(mainExecutor, callback)
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleCallStateChanged(state)
                }
            }
            legacyPhoneListener = listener
            @Suppress("DEPRECATION")
            tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        }
    }

    private fun handleCallStateChanged(state: Int) {
        if (!CallRecordStateStore.autoRecordOnCall.value) return
        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                CallRecordStateStore.appendLog("TelephonyCallback: CALL_STATE_OFFHOOK detected -> Auto-starting.")
                promoteToForeground("Auto-recording active phone call...")
                startRecordingSession(triggerReason = "CALL_STATE_OFFHOOK")
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (CallRecordStateStore.isRecording.value) {
                    CallRecordStateStore.appendLog("TelephonyCallback: CALL_STATE_IDLE detected -> Auto-stopping.")
                    stopRecordingSession(reason = "CALL_STATE_IDLE")
                }
            }
            TelephonyManager.CALL_STATE_RINGING -> {
                CallRecordStateStore.appendLog("TelephonyCallback: CALL_STATE_RINGING detected.")
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Call Record Lab Foreground Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps MediaRecorder alive while testing call recording in MagicOS background"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Call Record Lab Active")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    override fun onDestroy() {
        stopRecordingSession(reason = "SERVICE_DESTROY")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (telephonyCallback as? TelephonyCallback)?.let {
                telephonyManager?.unregisterTelephonyCallback(it)
            }
        } else {
            @Suppress("DEPRECATION")
            legacyPhoneListener?.let {
                telephonyManager?.listen(it, PhoneStateListener.LISTEN_NONE)
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "call_record_lab_fg_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START_MANUAL = "com.callrecordlab.poc.ACTION_START_MANUAL"
        const val ACTION_STOP_MANUAL = "com.callrecordlab.poc.ACTION_STOP_MANUAL"
        const val ACTION_UPDATE_AUTO_MONITOR = "com.callrecordlab.poc.ACTION_UPDATE_AUTO_MONITOR"
    }
}
