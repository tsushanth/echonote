package com.kreativekoala.echonote.ui.recording

import androidx.compose.ui.semantics.contentDescription
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.ui.components.LiveWaveformView
import com.kreativekoala.echonote.ui.components.lip
import com.kreativekoala.echonote.ui.theme.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.kreativekoala.echonote.service.LiveStatus
import com.kreativekoala.echonote.service.LiveTranscriptState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordingScreen(
    onDismiss: () -> Unit,
    /** After Save: the saved recording's id (it is in the database by then). */
    onSaved: (String) -> Unit = {},
    /** Start recording as soon as the screen opens (the big first-run button and the sample's "Record your own"). */
    autoStart: Boolean = false,
    viewModel: RecordingViewModel = hiltViewModel()
) {
    val isRecording by viewModel.isRecording.collectAsState()
    val isPaused by viewModel.isPaused.collectAsState()
    val elapsedTimeMs by viewModel.elapsedTimeMs.collectAsState()
    val meterLevels by viewModel.meterLevels.collectAsState()
    val showSaveDialog by viewModel.showSaveDialog.collectAsState()
    val recordingTitle by viewModel.recordingTitle.collectAsState()
    val selectedFormat by viewModel.selectedFormat.collectAsState()
    val selectedQuality by viewModel.selectedQuality.collectAsState()
    val isStereo by viewModel.isStereo.collectAsState()
    val showPermissionError by viewModel.showPermissionError.collectAsState()
    val showBatteryOptPrompt by viewModel.showBatteryOptPrompt.collectAsState()
    val gain by viewModel.gain.collectAsState()
    val soundEffectsEnabled by viewModel.soundEffectsEnabled.collectAsState()
    val hapticFeedbackEnabled by viewModel.hapticFeedbackEnabled.collectAsState()
    val bookmarkCount by viewModel.bookmarkCount.collectAsState()
    val liveEnabled by viewModel.liveEnabled.collectAsState()
    val liveState by viewModel.liveState.collectAsState()
    val context = LocalContext.current
    val recordLabel = stringResource(R.string.recordings_record)
    // Notification permission is asked when the first recording stops: the transcript notice is what it is for.
    val notifPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> com.kreativekoala.echonote.service.Funnel.notifPermission(granted, "first_recording_stop") }
    val vibrator = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    fun buzz() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(60)
            }
        } catch (_: Exception) {}
    }

    fun beep(start: Boolean) {
        try {
            val tone = if (start) ToneGenerator.TONE_PROP_BEEP2 else ToneGenerator.TONE_PROP_BEEP
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            tg.startTone(tone, 180)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ tg.release() }, 300)
        } catch (_: Exception) {}
    }

    fun beginRecording() {
        if (hapticFeedbackEnabled) buzz()
        if (soundEffectsEnabled) beep(true)
        viewModel.startRecording()
    }

    // The microphone is asked here, when Record is tapped, not at launch (1.15.29). A denial shows the dialog below, whose
    // "Open Settings" button is the way back once the system stops asking.
    val micLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        com.kreativekoala.echonote.service.Funnel.micPermission(granted)
        if (granted) beginRecording() else viewModel.showMicDenied()
    }

    fun onRecordTapped() {
        if (MicAccess.granted(context)) beginRecording()
        else micLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
    }

    // Saveable: a rotation must not start a second recording.
    var autoStartDone by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(autoStart) {
        if (autoStart && !autoStartDone && !isRecording) {
            autoStartDone = true
            onRecordTapped()
        }
    }

    // Battery optimization dialog (Xiaomi/MIUI)
    if (showBatteryOptPrompt) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissBatteryOptPrompt() },
            title = { Text(stringResource(R.string.battery_opt_title)) },
            text = { Text(stringResource(R.string.battery_opt_message)) },
            confirmButton = {
                Button(onClick = { viewModel.openBatteryOptSettings() }) {
                    Text(stringResource(R.string.battery_opt_open_settings))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissBatteryOptPrompt() }) {
                    Text(stringResource(R.string.battery_opt_dismiss))
                }
            }
        )
    }

    // Permission error dialog
    if (showPermissionError) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissPermissionError() },
            title = { Text(stringResource(R.string.permission_microphone_rationale)) },
            text = { Text(stringResource(R.string.recording_error_permission)) },
            confirmButton = {
                Button(onClick = {
                    viewModel.dismissPermissionError()
                    com.kreativekoala.echonote.service.Funnel.micSettingsOpened()
                    MicAccess.openAppSettings(context)
                }) {
                    // Existing translated "Open Settings" text (first used for the battery prompt).
                    Text(stringResource(R.string.battery_opt_open_settings))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissPermissionError() }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }

    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text(stringResource(R.string.recording_save_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = recordingTitle,
                        onValueChange = { viewModel.setTitle(it) },
                        label = { Text(stringResource(R.string.recording_name_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "${stringResource(selectedFormat.displayRes)} • ${stringResource(selectedQuality.displayRes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.saveRecording(onSaved)
                    onDismiss()
                }) {
                    Text(stringResource(R.string.recording_save))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    viewModel.discardRecording()
                    onDismiss()
                }) {
                    Text(stringResource(R.string.recording_discard), color = MaterialTheme.colorScheme.error)
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.recording_title_record)) },
                navigationIcon = {
                    IconButton(onClick = {
                        if (isRecording) viewModel.cancelRecording()
                        onDismiss()
                    }) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.recording_close))
                    }
                }
            )
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // While idle the settings panel needs the room (its wrapped chips make it taller), so the top gap is fixed.
                if (isRecording) Spacer(modifier = Modifier.weight(1f)) else Spacer(modifier = Modifier.height(8.dp))

                // Timer display
                val totalSeconds = elapsedTimeMs / 1000
                val hours = totalSeconds / 3600
                val minutes = (totalSeconds % 3600) / 60
                val seconds = totalSeconds % 60
                val timeText = if (hours > 0) {
                    String.format("%d:%02d:%02d", hours, minutes, seconds)
                } else {
                    String.format("%02d:%02d", minutes, seconds)
                }

                Text(
                    text = timeText,
                    style = TimerTextStyle.copy(fontSize = 72.sp, fontWeight = FontWeight.SemiBold),
                    color = if (isRecording && !isPaused) EchoTheme.colors.record else MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(24.dp))

                // Live waveform
                if (isRecording) {
                    LiveWaveformView(
                        levels = meterLevels,
                        isStereo = isStereo,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    )
                } else {
                    Spacer(modifier = Modifier.height(120.dp))
                }

                // Live transcript (Settings switch, ON for fresh installs of 1.15.30+; nothing is added to the layout when off
                // or when no engine on this phone can give live words)
                if (isRecording && liveEnabled && liveState.status != LiveStatus.NO_ENGINE) {
                    Spacer(modifier = Modifier.height(16.dp))
                    LiveTranscriptArea(liveState)
                }

                Spacer(modifier = Modifier.height(32.dp))

                // Controls
                Row(
                    horizontalArrangement = Arrangement.spacedBy(40.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isRecording) {
                        // Stop button
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable {
                                    if (hapticFeedbackEnabled) buzz()
                                    if (soundEffectsEnabled) beep(false)
                                    viewModel.stopRecording()
                                    if (com.kreativekoala.echonote.service.NotifPermissionAsk.shouldAsk(context)) {
                                        com.kreativekoala.echonote.service.NotifPermissionAsk.markAsked(context)
                                        notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = stringResource(R.string.recording_stop),
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(28.dp)
                            )
                        }

                        // Pause/Resume button
                        Box(modifier = Modifier.padding(bottom = 4.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(80.dp)
                                    .lip(CircleShape, color = EchoTheme.colors.recordWash)
                                    .clip(CircleShape)
                                    .background(EchoTheme.colors.record)
                                    .clickable {
                                        if (isPaused) viewModel.resumeRecording() else viewModel.pauseRecording()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                    contentDescription = if (isPaused) stringResource(R.string.recording_resume) else stringResource(R.string.recording_pause),
                                    tint = Color.White,
                                    modifier = Modifier.size(36.dp)
                                )
                            }
                        }

                        // Bookmark button: marks the current moment of the recording
                        IconButton(
                            onClick = {
                                if (hapticFeedbackEnabled) buzz()
                                viewModel.addBookmark()
                            },
                            modifier = Modifier.size(56.dp)
                        ) {
                            BadgedBox(badge = { if (bookmarkCount > 0) Badge { Text("$bookmarkCount") } }) {
                                Icon(
                                    Icons.Default.BookmarkAdd,
                                    contentDescription = stringResource(R.string.recording_add_bookmark),
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }
                    } else {
                        // Record button
                        Box(modifier = Modifier.padding(bottom = 4.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(80.dp)
                                    .lip(CircleShape, color = EchoTheme.colors.recordWash)
                                    .clip(CircleShape)
                                    .background(EchoTheme.colors.record)
                                    // The button is a plain red circle: without a label TalkBack reads nothing for it.
                                    .semantics { contentDescription = recordLabel }
                                    .clickable {
                                        com.kreativekoala.echonote.service.Funnel.recordTapped("recorder")
                                        onRecordTapped()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .background(Color.White, RoundedCornerShape(6.dp))
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(32.dp))

                // Format/Quality selectors (only when not recording)
                if (!isRecording) {
                    Box(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    RecordingSettingsPanel(
                        format = selectedFormat,
                        onFormat = { viewModel.setFormat(it) },
                        quality = selectedQuality,
                        onQuality = { viewModel.setQuality(it) },
                        isStereo = isStereo,
                        onStereo = { viewModel.setStereo(it) },
                        gain = gain,
                        onGain = { viewModel.setGain(it) }
                    )
                    }
                }

                if (isRecording) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun RecordingSettingsPanel(
    format: com.kreativekoala.echonote.data.model.AudioFormat,
    onFormat: (com.kreativekoala.echonote.data.model.AudioFormat) -> Unit,
    quality: com.kreativekoala.echonote.data.model.RecordingQuality,
    onQuality: (com.kreativekoala.echonote.data.model.RecordingQuality) -> Unit,
    isStereo: Boolean,
    onStereo: (Boolean) -> Unit,
    gain: Float,
    onGain: (Float) -> Unit
) {
    val formats = listOf(
        com.kreativekoala.echonote.data.model.AudioFormat.COMPRESSED to stringResource(R.string.recording_format_m4a),
        com.kreativekoala.echonote.data.model.AudioFormat.UNCOMPRESSED to stringResource(R.string.recording_format_m4a_320)
    )
    val qualities = com.kreativekoala.echonote.data.model.RecordingQuality.entries
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Chips wrap onto a new line when a language's labels do not fit, so no label is cut or broken mid-word.
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.recording_format), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                formats.forEach { (value, label) ->
                    FilterChip(selected = format == value, onClick = { onFormat(value) }, label = { Text(label, maxLines = 1) })
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.recording_quality), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                qualities.forEach { q ->
                    FilterChip(selected = quality == q, onClick = { onQuality(q) }, label = { Text(stringResource(q.displayRes), maxLines = 1) })
                }
            }
        }
        SettingRow(label = stringResource(R.string.recording_stereo)) {
            Switch(checked = isStereo, onCheckedChange = onStereo)
        }
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.recording_mic_gain), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    text = "%.1f\u00D7".format(gain),
                    style = TimerTextStyle.copy(fontSize = 14.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Slider(
                value = gain,
                onValueChange = onGain,
                valueRange = 0.5f..2.0f,
                steps = 5,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant,
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent
                ),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun SettingRow(label: String, control: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        control()
    }
}

@Composable
private fun LiveTranscriptArea(state: LiveTranscriptState) {
    val scroll = rememberScrollState()
    LaunchedEffect(state.text) { scroll.scrollTo(scroll.maxValue) }
    val hint = when (state.status) {
        LiveStatus.NO_MODEL -> stringResource(R.string.live_transcript_no_model)
        LiveStatus.UNAVAILABLE -> stringResource(R.string.live_transcript_unavailable)
        LiveStatus.NOT_FOR_LANGUAGE -> stringResource(R.string.live_transcript_not_for_language)
        LiveStatus.STARTING -> stringResource(R.string.live_transcript_starting)
        LiveStatus.LISTENING -> if (state.text.isEmpty()) stringResource(R.string.live_transcript_listening) else null
        LiveStatus.OFF, LiveStatus.NO_ENGINE -> null
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(
            text = stringResource(R.string.live_transcript_label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        Box(modifier = Modifier.fillMaxWidth().height(116.dp).verticalScroll(scroll)) {
            if (hint != null) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
            } else {
                Text(
                    text = state.text,
                    style = TranscriptTextStyle,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
        }
    }
}
