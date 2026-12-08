package com.callrecordlab.poc

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var mediaPlayer: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CallRecordStateStore.refreshRecordings(this)

        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    background = Color(0xFFF8FAFC),
                    surface = Color(0xFFFFFFFF),
                    onBackground = Color(0xFF111827),
                    onSurface = Color(0xFF111827),
                    primary = Color(0xFF111827)
                )
            ) {
                CallRecordLabSingleScreen(
                    onTogglePlayback = { file, onFinished ->
                        toggleAudioPlayback(file, onFinished)
                    },
                    onShareRecording = { file ->
                        shareRecordingViaFileProvider(file)
                    },
                    onDeleteRecording = { file ->
                        stopPlayback()
                        if (file.exists()) file.delete()
                        CallRecordStateStore.appendLog("Deleted recording: ${file.name}")
                        CallRecordStateStore.refreshRecordings(this)
                    }
                )
            }
        }
    }

    private fun toggleAudioPlayback(file: File, onFinished: () -> Unit): Boolean {
        if (mediaPlayer?.isPlaying == true) {
            stopPlayback()
            return false
        }
        stopPlayback()
        return try {
            val mp = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                setOnCompletionListener {
                    stopPlayback()
                    onFinished()
                }
                start()
            }
            mediaPlayer = mp
            CallRecordStateStore.appendLog("Playing ${file.name}")
            true
        } catch (e: Exception) {
            CallRecordStateStore.appendLog("Playback error: ${e.message}")
            false
        }
    }

    private fun stopPlayback() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    private fun shareRecordingViaFileProvider(file: File) {
        try {
            val uri = FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                file
            )
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "audio/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share ${file.name}"))
        } catch (e: Exception) {
            CallRecordStateStore.appendLog("Share failed: ${e.message}")
        }
    }

    override fun onDestroy() {
        stopPlayback()
        super.onDestroy()
    }
}

@Composable
fun CallRecordLabSingleScreen(
    onTogglePlayback: (File, () -> Unit) -> Boolean,
    onShareRecording: (File) -> Unit,
    onDeleteRecording: (File) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasMicPermission by remember { mutableStateOf(checkPerm(context, Manifest.permission.RECORD_AUDIO)) }
    var hasPhonePermission by remember { mutableStateOf(checkPerm(context, Manifest.permission.READ_PHONE_STATE)) }
    var hasNotifPermission by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                checkPerm(context, Manifest.permission.POST_NOTIFICATIONS)
            } else true
        )
    }
    var isAccessibilityOn by remember {
        mutableStateOf(CallRecordAccessibilityService.isAccessibilityServiceEnabled(context))
    }
    var isBatteryOptIgnored by remember {
        mutableStateOf(checkBatteryOptimizationIgnored(context))
    }

    val selectedSource by CallRecordStateStore.selectedSource.collectAsState()
    val autoRecordOnCall by CallRecordStateStore.autoRecordOnCall.collectAsState()
    val isRecording by CallRecordStateStore.isRecording.collectAsState()
    val currentAmplitude by CallRecordStateStore.currentAmplitude.collectAsState()
    val elapsedSeconds by CallRecordStateStore.elapsedSeconds.collectAsState()
    val diagnosticLogs by CallRecordStateStore.diagnosticLogs.collectAsState()
    val recordings by CallRecordStateStore.recordings.collectAsState()

    var activePlayingPath by remember { mutableStateOf<String?>(null) }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
        CallRecordStateStore.appendLog("RECORD_AUDIO permission: ${if (granted) "GRANTED" else "DENIED"}")
    }

    val phonePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPhonePermission = granted
        CallRecordStateStore.appendLog("READ_PHONE_STATE permission: ${if (granted) "GRANTED" else "DENIED"}")
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifPermission = granted
        CallRecordStateStore.appendLog("POST_NOTIFICATIONS permission: ${if (granted) "GRANTED" else "DENIED"}")
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMicPermission = checkPerm(context, Manifest.permission.RECORD_AUDIO)
                hasPhonePermission = checkPerm(context, Manifest.permission.READ_PHONE_STATE)
                hasNotifPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    checkPerm(context, Manifest.permission.POST_NOTIFICATIONS)
                } else true
                isAccessibilityOn = CallRecordAccessibilityService.isAccessibilityServiceEnabled(context)
                isBatteryOptIgnored = checkBatteryOptimizationIgnored(context)
                CallRecordStateStore.refreshRecordings(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFFF8FAFC)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // App Title Banner
            item {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Call Record Lab",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF111827)
                    )
                    Text(
                        text = "Honor X9d (MagicOS / Android 14–16) Two-Way Audio PoC · کال ریکارڈنگ ٹیسٹ لیب",
                        fontSize = 13.sp,
                        color = Color(0xFF475569),
                        lineHeight = 22.sp
                    )
                }
            }

            // CARD 1: Permissions & Setup Status Card (Top)
            item {
                LabCard(
                    title = "1. Permissions & Setup Status",
                    urduSubtitle = "ضروری اجازت نامے اور سسٹم سیٹ اپ"
                ) {
                    PermissionRow(
                        title = "Microphone (RECORD_AUDIO)",
                        urduText = "آواز ریکارڈ کرنے کی اجازت",
                        isGranted = hasMicPermission,
                        grantedLabel = "GRANTED",
                        missingLabel = "MISSING",
                        buttonLabel = if (hasMicPermission) "Verified" else "Grant"
                    ) {
                        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }

                    HorizontalDivider(color = Color(0xFFE2E8F0))

                    PermissionRow(
                        title = "Phone State (READ_PHONE_STATE)",
                        urduText = "کال شروع اور ختم ہونے کا پتہ لگانے کے لیے",
                        isGranted = hasPhonePermission,
                        grantedLabel = "GRANTED",
                        missingLabel = "MISSING",
                        buttonLabel = if (hasPhonePermission) "Verified" else "Grant"
                    ) {
                        phonePermLauncher.launch(Manifest.permission.READ_PHONE_STATE)
                    }

                    HorizontalDivider(color = Color(0xFFE2E8F0))

                    PermissionRow(
                        title = "Notifications (POST_NOTIFICATIONS)",
                        urduText = "پس منظر میں ریکارڈنگ نوٹیفکیشن کے لیے",
                        isGranted = hasNotifPermission,
                        grantedLabel = "GRANTED",
                        missingLabel = "MISSING",
                        buttonLabel = if (hasNotifPermission) "Verified" else "Grant"
                    ) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }

                    HorizontalDivider(color = Color(0xFFE2E8F0))

                    PermissionRow(
                        title = "Accessibility Service (\"Call Record Helper\")",
                        urduText = "دو طرفہ کال آڈیو کے لیے ایکسیسبلٹی سروس آن کریں",
                        isGranted = isAccessibilityOn,
                        grantedLabel = "ON",
                        missingLabel = "OFF",
                        buttonLabel = "Settings"
                    ) {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }

                    HorizontalDivider(color = Color(0xFFE2E8F0))

                    PermissionRow(
                        title = "Ignore Battery Optimization (MagicOS)",
                        urduText = "میجک او ایس کو بیک گراؤنڈ ریکارڈنگ بند کرنے سے روکیں",
                        isGranted = isBatteryOptIgnored,
                        grantedLabel = "ACTIVE",
                        missingLabel = "RESTRICTED",
                        buttonLabel = "Allow"
                    ) {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        context.startActivity(intent)
                    }
                }
            }

            // CARD 2: Audio Source Selector & Recording Controls Card (Middle)
            item {
                LabCard(
                    title = "2. Audio Source & Recording Controls",
                    urduSubtitle = "آڈیو سورس منتخب کریں اور ریکارڈنگ ٹیسٹ چلائیں"
                ) {
                    Text(
                        text = "MediaRecorder.AudioSource Options",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF111827)
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    AudioSourceOption.entries.forEach { option ->
                        val isSelected = selectedSource == option
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .border(
                                    width = 1.dp,
                                    color = if (isSelected) Color(0xFF111827) else Color(0xFFE2E8F0),
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .background(if (isSelected) Color(0xFFF1F5F9) else Color.White)
                                .clickable(enabled = !isRecording) {
                                    CallRecordStateStore.setSelectedSource(option)
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = {
                                    if (!isRecording) CallRecordStateStore.setSelectedSource(option)
                                }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = option.label,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = Color(0xFF111827)
                                )
                                Text(
                                    text = option.urduHint,
                                    fontSize = 12.sp,
                                    color = Color(0xFF475569),
                                    lineHeight = 20.sp
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Auto-Record Toggle Switch
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .border(1.dp, Color(0xFFE2E8F0), RoundedCornerShape(10.dp))
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Auto-Record on Phone Call",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF111827)
                            )
                            Text(
                                text = "کال پر خودکار ریکارڈنگ (OFFHOOK -> IDLE)",
                                fontSize = 12.sp,
                                color = Color(0xFF475569),
                                lineHeight = 20.sp
                            )
                        }
                        Switch(
                            checked = autoRecordOnCall,
                            onCheckedChange = { enabled ->
                                CallRecordStateStore.setAutoRecord(enabled)
                                val serviceIntent = Intent(context, CallRecordForegroundService::class.java).apply {
                                    action = CallRecordForegroundService.ACTION_UPDATE_AUTO_MONITOR
                                }
                                ContextCompat.startForegroundService(context, serviceIntent)
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Real-time Audio Level Meter + Live Recording Timer
                    val normalizedLevel = (currentAmplitude / 32767f).coerceIn(0f, 1f)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFFF8FAFC))
                            .border(1.dp, Color(0xFFE2E8F0), RoundedCornerShape(10.dp))
                            .padding(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Audio Level (maxAmplitude: $currentAmplitude)",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF111827)
                            )
                            Text(
                                text = formatTimer(elapsedSeconds),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = if (isRecording) Color(0xFFDC2626) else Color(0xFF111827)
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { normalizedLevel },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                                .clip(RoundedCornerShape(5.dp)),
                            color = if (currentAmplitude > 100) Color(0xFF16A34A) else Color(0xFF94A3B8),
                            trackColor = Color(0xFFE2E8F0)
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Big Manual Start / Stop Recording Button
                    Button(
                        onClick = {
                            val action = if (isRecording) {
                                CallRecordForegroundService.ACTION_STOP_MANUAL
                            } else {
                                CallRecordForegroundService.ACTION_START_MANUAL
                            }
                            val intent = Intent(context, CallRecordForegroundService::class.java).apply {
                                this.action = action
                            }
                            ContextCompat.startForegroundService(context, intent)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRecording) Color(0xFFDC2626) else Color(0xFF111827),
                            contentColor = Color.White
                        )
                    ) {
                        Text(
                            text = if (isRecording) {
                                "STOP RECORDING · ریکارڈنگ بند کریں"
                            } else {
                                "START MANUAL RECORDING · ریکارڈنگ شروع کریں"
                            },
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Compact On-Screen Diagnostic Log Box (3-4 lines, scrollable)
                    Text(
                        text = "Diagnostic Log · تشخیصی لاگ",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF475569)
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(92.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFFF8FAFC))
                            .border(1.dp, Color(0xFFE2E8F0), RoundedCornerShape(8.dp))
                            .padding(8.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            diagnosticLogs.takeLast(4).forEach { line ->
                                Text(
                                    text = line,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (line.contains("Exception") || line.contains("ERROR") || line.contains("blocked")) {
                                        Color(0xFFDC2626)
                                    } else {
                                        Color(0xFF111827)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // CARD 3: Local Recordings List Card (Bottom)
            item {
                LabCard(
                    title = "3. Local Recordings (.m4a)",
                    urduSubtitle = "فون میں محفوظ شدہ ٹیسٹ ریکارڈنگز (Music/CallRecordTests)"
                ) {
                    if (recordings.isEmpty()) {
                        Text(
                            text = "No test recordings saved yet. Tap Start Recording above to test an AudioSource.\nابھی تک کوئی ریکارڈنگ محفوظ نہیں ہوئی۔",
                            fontSize = 13.sp,
                            color = Color(0xFF64748B),
                            lineHeight = 20.sp
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            recordings.forEach { item ->
                                val isPlayingThis = activePlayingPath == item.file.absolutePath
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .border(1.dp, Color(0xFFE2E8F0), RoundedCornerShape(10.dp))
                                        .background(Color(0xFFF8FAFC))
                                        .padding(12.dp)
                                ) {
                                    Text(
                                        text = item.fileName,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        color = Color(0xFF111827)
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "Source: ${item.audioSourceUsed} · Duration: ${formatDurationMs(item.durationMs)} · Size: ${formatFileSize(item.sizeBytes)}",
                                        fontSize = 12.sp,
                                        color = Color(0xFF475569)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                val nowPlaying = onTogglePlayback(item.file) {
                                                    activePlayingPath = null
                                                }
                                                activePlayingPath = if (nowPlaying) item.file.absolutePath else null
                                            }
                                        ) {
                                            Text(if (isPlayingThis) "Pause" else "Play")
                                        }
                                        OutlinedButton(onClick = { onShareRecording(item.file) }) {
                                            Text("Share")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                if (isPlayingThis) activePlayingPath = null
                                                onDeleteRecording(item.file)
                                            },
                                            colors = ButtonDefaults.outlinedButtonColors(
                                                contentColor = Color(0xFFDC2626)
                                            )
                                        ) {
                                            Text("Delete")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LabCard(
    title: String,
    urduSubtitle: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        border = BorderStroke(1.dp, Color(0xFFE2E8F0))
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF111827)
            )
            Text(
                text = urduSubtitle,
                fontSize = 13.sp,
                color = Color(0xFF475569),
                lineHeight = 22.sp
            )
            Spacer(modifier = Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
fun PermissionRow(
    title: String,
    urduText: String,
    isGranted: Boolean,
    grantedLabel: String,
    missingLabel: String,
    buttonLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF111827)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (isGranted) "[$grantedLabel]" else "[$missingLabel]",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = if (isGranted) Color(0xFF16A34A) else Color(0xFFDC2626)
                )
            }
            Text(
                text = urduText,
                fontSize = 12.sp,
                color = Color(0xFF475569),
                lineHeight = 20.sp
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedButton(onClick = onClick) {
            Text(text = buttonLabel, fontSize = 12.sp)
        }
    }
}

private fun checkPerm(context: Context, perm: String): Boolean {
    return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
}

private fun checkBatteryOptimizationIgnored(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun formatTimer(seconds: Long): String {
    val mins = seconds / 60
    val secs = seconds % 60
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

private fun formatDurationMs(durationMs: Long): String {
    val totalSec = (durationMs / 1000L).coerceAtLeast(1L)
    return formatTimer(totalSec)
}

private fun formatFileSize(bytes: Long): String {
    return if (bytes >= 1024 * 1024) {
        String.format(Locale.US, "%.2f MB", bytes / (1024f * 1024f))
    } else {
        String.format(Locale.US, "%.1f KB", (bytes / 1024f).coerceAtLeast(0.1f))
    }
}
