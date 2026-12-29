package com.kreativekoala.echonote.ui.settings

import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.kreativekoala.echonote.BuildConfig
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.data.model.AudioFormat
import com.kreativekoala.echonote.data.model.RecordingQuality
import com.kreativekoala.echonote.data.model.TranscriptionEngine
import com.kreativekoala.echonote.service.AsrEngine
import com.kreativekoala.echonote.service.DeviceMemory
import com.kreativekoala.echonote.service.EnginePlan
import com.kreativekoala.echonote.service.LanguageSupport
import com.kreativekoala.echonote.service.Resolution
import com.kreativekoala.echonote.service.SupportLevel
import com.kreativekoala.echonote.service.UncertainWords
import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.util.Constants
import com.kreativekoala.echonote.util.StoreLinks
import com.kreativekoala.echonote.feedback.ExitFeedback
import androidx.compose.ui.graphics.Color
import com.kreativekoala.crosspromokit.models.AppId
import com.kreativekoala.crosspromokit.view.CrossPromoSection

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val selectedFormat by viewModel.defaultFormat.collectAsState()
    val selectedQuality by viewModel.defaultQuality.collectAsState()
    val autoLocation by viewModel.autoLocation.collectAsState()
    val stereoDefault by viewModel.stereoDefault.collectAsState()
    val transcriptionLanguage by viewModel.transcriptionLanguage.collectAsState()
    val transcriptionEngine by viewModel.transcriptionEngine.collectAsState()
    val identifySpeakers by viewModel.identifySpeakers.collectAsState()
    val markUncertainWords by viewModel.markUncertainWords.collectAsState()
    val storageUsed by viewModel.storageUsed.collectAsState()
    val totalRecordingsCount by viewModel.totalRecordingsCount.collectAsState()
    val totalDuration by viewModel.totalDuration.collectAsState()
    val availableSpace by viewModel.availableSpace.collectAsState()
    val autoCopyTranscript by viewModel.autoCopyTranscript.collectAsState()
    val transcriptReadyNotif by viewModel.transcriptReadyNotif.collectAsState()
    val autoDeleteAudio by viewModel.autoDeleteAudioAfterTranscription.collectAsState()
    val soundEffectsEnabled by viewModel.soundEffectsEnabled.collectAsState()
    val hapticFeedbackEnabled by viewModel.hapticFeedbackEnabled.collectAsState()
    val contributeVoiceData by viewModel.contributeVoiceData.collectAsState()
    val context = LocalContext.current
    // Whether Android lets the app post notifications; checked again whenever the app comes back (e.g. from Settings).
    var canPostNotifs by remember { mutableStateOf(com.kreativekoala.echonote.service.TranscriptNotifier.canPost(context)) }
    DisposableEffect(Unit) {
        val owner = androidx.lifecycle.ProcessLifecycleOwner.get()
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_START) canPostNotifs = com.kreativekoala.echonote.service.TranscriptNotifier.canPost(context)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val openNotifSettings = {
        com.kreativekoala.echonote.util.UiFeedback.startActivity(
            context,
            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
        ) || com.kreativekoala.echonote.util.UiFeedback.startActivity(
            context,
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        )
    }
    val notifPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        canPostNotifs = com.kreativekoala.echonote.service.TranscriptNotifier.canPost(context)
        // On either way: after a denial the switch shows Off with the "turned off in Settings" line and its link.
        viewModel.setTranscriptReadyNotif(true)
        if (!(granted && canPostNotifs)) com.kreativekoala.echonote.util.UiFeedback.show(context, R.string.settings_notifications_blocked)
    }
    val setTranscriptNotif: (Boolean) -> Unit = { on ->
        if (!on) viewModel.setTranscriptReadyNotif(false)
        else {
            val activity = context as? android.app.Activity
            val canAsk = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                (com.kreativekoala.echonote.service.NotifPermissionAsk.shouldAsk(context) ||
                    (activity != null && androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)))
            when (NotifSwitch.onTurnOn(canPostNotifs, canAsk)) {
                NotifSwitch.TurnOn.SET -> viewModel.setTranscriptReadyNotif(true)
                NotifSwitch.TurnOn.ASK_PERMISSION -> {
                    com.kreativekoala.echonote.service.NotifPermissionAsk.markAsked(context)
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                NotifSwitch.TurnOn.OPEN_SETTINGS -> {
                    viewModel.setTranscriptReadyNotif(true)
                    com.kreativekoala.echonote.util.UiFeedback.show(context, R.string.settings_notifications_blocked)
                    openNotifSettings()
                }
            }
        }
    }
    var showAcknowledgments by remember { mutableStateOf(false) }
    // Location is asked for only when the user turns place tagging on; a denial leaves the switch off.
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.setAutoLocation(granted)
        // "Don't ask again" answers No at once with no dialog: say where to turn it on instead of a switch that will not move.
        if (!granted) com.kreativekoala.echonote.util.UiFeedback.show(context, R.string.feedback_location_denied)
    }
    val onAutoLocationChange: (Boolean) -> Unit = { enabled ->
        val hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (enabled && !hasPermission) {
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
        } else {
            viewModel.setAutoLocation(enabled)
        }
    }

    if (showAcknowledgments) {
        AcknowledgmentsScreen(onBack = { showAcknowledgments = false })
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text(stringResource(R.string.settings_title)) })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsSectionHeader(stringResource(R.string.settings_section_recording_defaults))

            SettingsRow(
                icon = Icons.Default.AudioFile,
                title = stringResource(R.string.settings_default_format),
                subtitle = stringResource(selectedFormat.displayRes)
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AudioFormat.entries.forEach { format ->
                        FilterChip(
                            selected = selectedFormat == format,
                            onClick = { viewModel.setFormat(format) },
                            label = { Text(stringResource(format.chipRes), maxLines = 1) }
                        )
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            SettingsRow(
                icon = Icons.Default.HighQuality,
                title = stringResource(R.string.settings_default_quality),
                subtitle = stringResource(selectedQuality.displayRes)
            ) {
                // Wraps onto a second line when the labels of a language do not fit, so no label is cut or broken mid-word.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    RecordingQuality.entries.forEach { quality ->
                        FilterChip(
                            selected = selectedQuality == quality,
                            onClick = { viewModel.setQuality(quality) },
                            label = { Text(stringResource(quality.displayRes), maxLines = 1) }
                        )
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.setStereo(!stereoDefault) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.GraphicEq,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_stereo_recording), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.settings_stereo_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = stereoDefault, onCheckedChange = { viewModel.setStereo(it) })
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onAutoLocationChange(!autoLocation) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.LocationOn,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_auto_tag_location), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.settings_auto_tag_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = autoLocation, onCheckedChange = onAutoLocationChange)
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            val totalMem = DeviceMemory.totalBytes(LocalContext.current)
            var showLanguagePicker by remember { mutableStateOf(false) }
            val languageResolution = EnginePlan.resolve(transcriptionLanguage, totalMem)
            val levelLabel = (languageResolution as? Resolution.Run)?.level?.let {
                stringResource(if (it == SupportLevel.EXPERIMENTAL) R.string.language_badge_experimental else R.string.language_badge_supported)
            }
            val languageSubtitle = buildString {
                append(transcriptionLanguage.nativeName)
                if (transcriptionLanguage.nativeName != transcriptionLanguage.displayName) append(" (").append(transcriptionLanguage.displayName).append(")")
                if (levelLabel != null) append(", ").append(levelLabel)
            }
            SettingsRow(
                icon = Icons.Default.Translate,
                title = stringResource(R.string.settings_transcription_language_title),
                subtitle = languageSubtitle
            ) {
                Column {
                    OutlinedButton(onClick = { showLanguagePicker = true }) { Text(stringResource(R.string.language_picker_title)) }
                    val resolved = languageResolution
                    if (resolved is Resolution.Run && resolved.level == SupportLevel.EXPERIMENTAL) {
                        Text(
                            text = if (LanguageSupport.hasDialectWarning(transcriptionLanguage)) stringResource(R.string.language_dialect_warning, transcriptionLanguage.displayName)
                            else stringResource(R.string.settings_language_experimental_note, transcriptionLanguage.displayName, resolved.pick.errorPct.toInt()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
            if (showLanguagePicker) {
                LanguagePickerDialog(
                    selected = transcriptionLanguage,
                    totalMemBytes = totalMem,
                    onSelect = { viewModel.setTranscriptionLanguage(it); showLanguagePicker = false },
                    onDismiss = { showLanguagePicker = false }
                )
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            SettingsRow(
                icon = Icons.Default.GraphicEq,
                title = stringResource(R.string.settings_transcription_quality_title),
                subtitle = stringResource(transcriptionEngine.summaryRes)
            ) {
                Column {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TranscriptionEngine.entries.forEach { engine ->
                            FilterChip(
                                selected = transcriptionEngine == engine,
                                onClick = { viewModel.setTranscriptionEngine(engine) },
                                label = { Text(stringResource(engine.displayRes)) }
                            )
                        }
                    }
                    if (transcriptionEngine == TranscriptionEngine.ACCURATE || !EnginePlan.fastIsUsable(transcriptionLanguage)) {
                        val best = EnginePlan.bestForLanguage(transcriptionLanguage)
                        val plan = EnginePlan.resolve(transcriptionLanguage, DeviceMemory.totalBytes(LocalContext.current))
                        val lang = transcriptionLanguage.displayName
                        val note = when {
                            plan is Resolution.NeedsBiggerPhone && !EnginePlan.fastIsUsable(transcriptionLanguage) ->
                                stringResource(R.string.settings_accurate_needs_bigger, lang, plan.best.engine.displayName, plan.best.engine.downloadMb)
                            plan is Resolution.NeedsBiggerPhone ->
                                stringResource(R.string.settings_accurate_lowram_fast, lang)
                            best == AsrEngine.VOSK ->
                                "For $lang, Fast is already the best model we have, so Accurate uses it. Speaker labels are not available."
                            plan is Resolution.Run && plan.engine == AsrEngine.VOSK ->
                                stringResource(R.string.settings_accurate_lowram_fast, lang)
                            plan is Resolution.Run && plan.engine != best ->
                                stringResource(R.string.settings_accurate_lowram_smaller, plan.engine.downloadMb)
                            plan is Resolution.Run && !transcriptionLanguage.hasVosk ->
                                stringResource(R.string.settings_accurate_fast_unavailable, lang, plan.engine.displayName, plan.engine.downloadMb)
                            plan is Resolution.Run && !EnginePlan.fastIsUsable(transcriptionLanguage) ->
                                stringResource(R.string.settings_accurate_fast_poor, lang, plan.engine.displayName, plan.engine.downloadMb)
                            else ->
                                "For $lang, Accurate uses ${best.displayName} (${best.downloadMb} MB download, once)."
                        }
                        Text(
                            text = note,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.setIdentifySpeakers(!identifySpeakers) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.RecordVoiceOver,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_label_speakers), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.settings_label_speakers_desc, 46),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = identifySpeakers, onCheckedChange = { viewModel.setIdentifySpeakers(it) })
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.setMarkUncertainWords(!markUncertainWords) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Spellcheck,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.flags_setting_title), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.flags_setting_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (markUncertainWords && transcriptionEngine == TranscriptionEngine.ACCURATE &&
                        !UncertainWords.supports(transcriptionLanguage, EnginePlan.forLanguage(transcriptionLanguage, DeviceMemory.totalBytes(LocalContext.current)))
                    ) {
                        Text(
                            stringResource(R.string.flags_setting_unsupported, transcriptionLanguage.displayName),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
                Switch(checked = markUncertainWords, onCheckedChange = { viewModel.setMarkUncertainWords(it) })
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.setAutoCopyTranscript(!autoCopyTranscript) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.ContentCopy,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_auto_copy), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.settings_auto_copy_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = autoCopyTranscript, onCheckedChange = { viewModel.setAutoCopyTranscript(it) })
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            // Off switch for the "Transcript ready" notification; its label is the notification's own approved title.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { setTranscriptNotif(!NotifSwitch.shown(transcriptReadyNotif, canPostNotifs)) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Notifications,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Text(stringResource(R.string.notif_transcript_ready_title), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = NotifSwitch.shown(transcriptReadyNotif, canPostNotifs), onCheckedChange = { setTranscriptNotif(it) })
            }
            if (NotifSwitch.blocked(transcriptReadyNotif, canPostNotifs)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.settings_notifications_blocked),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { openNotifSettings() }) { Text(stringResource(R.string.battery_opt_open_settings)) }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.setAutoDeleteAudioAfterTranscription(!autoDeleteAudio) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.DeleteSweep,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_auto_delete_audio), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.settings_auto_delete_audio_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = autoDeleteAudio, onCheckedChange = { viewModel.setAutoDeleteAudioAfterTranscription(it) })
            }

            LiveTranscriptSettingRow()
            com.kreativekoala.echonote.ui.lifecycle.LifecycleSettingRow() // hidden unless the optional usage information is on

            Spacer(modifier = Modifier.height(16.dp))

            SettingsSectionHeader(stringResource(R.string.settings_section_storage))

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.Storage, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(storageUsed, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.storage_used), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.MicNone, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("$totalRecordingsCount", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.storage_recordings), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.Timer, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(totalDuration, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.storage_total_time), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (availableSpace.isNotEmpty()) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.SdCard, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(availableSpace, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            Text(stringResource(R.string.storage_free), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            SettingsSectionHeader(stringResource(R.string.settings_section_feedback))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.setSoundEffectsEnabled(!soundEffectsEnabled) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.VolumeUp,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_sound_effects), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.settings_sound_effects_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = soundEffectsEnabled, onCheckedChange = { viewModel.setSoundEffectsEnabled(it) })
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.setHapticFeedbackEnabled(!hapticFeedbackEnabled) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Vibration,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_haptic), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.settings_haptic_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = hapticFeedbackEnabled, onCheckedChange = { viewModel.setHapticFeedbackEnabled(it) })
            }

            Spacer(modifier = Modifier.height(16.dp))

            SettingsSectionHeader(stringResource(R.string.settings_section_privacy))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.setContributeVoiceData(!contributeVoiceData) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.VolunteerActivism,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_contribute_voice), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.settings_contribute_voice_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = contributeVoiceData, onCheckedChange = { viewModel.setContributeVoiceData(it) })
            }

            Spacer(modifier = Modifier.height(16.dp))

            SettingsSectionHeader(stringResource(R.string.settings_section_about))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_app_name), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.settings_version_format, BuildConfig.VERSION_NAME),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        com.kreativekoala.echonote.util.UiFeedback.startActivity(context, Intent(Intent.ACTION_VIEW, Uri.parse(Constants.Premium.PRIVACY_POLICY_URL)))
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.PrivacyTip,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Text(stringResource(R.string.settings_privacy_policy), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Icon(
                    Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        com.kreativekoala.echonote.util.UiFeedback.startActivity(context, Intent(Intent.ACTION_VIEW, Uri.parse(Constants.Premium.TERMS_OF_SERVICE_URL)))
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Gavel,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Text(stringResource(R.string.settings_terms_of_service), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Icon(
                    Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { if (!StoreLinks.openRateListing(context)) com.kreativekoala.echonote.util.UiFeedback.show(context, R.string.feedback_no_app) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Star,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Text(stringResource(R.string.settings_rate_app), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Icon(
                    Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // The structured question first (ExitFeedback); email if it cannot open. "Email us" below stays one tap away.
                    .clickable { if (!ExitFeedback.onSettingsFeedback(context) && !StoreLinks.openFeedback(context)) com.kreativekoala.echonote.util.UiFeedback.show(context, R.string.feedback_no_app) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Feedback,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Text(stringResource(R.string.settings_send_feedback), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { if (!StoreLinks.openFeedback(context)) com.kreativekoala.echonote.util.UiFeedback.show(context, R.string.feedback_no_app) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Email,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Text(stringResource(R.string.settings_email_us), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Icon(
                    Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }

            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showAcknowledgments = true }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Description,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Text(stringResource(R.string.settings_acknowledgments), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            CrossPromoSection(currentApp = AppId.CLEARVOICE)

            Spacer(modifier = Modifier.height(32.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AcknowledgmentsScreen(onBack: () -> Unit) {
    var showLicenseTexts by remember { mutableStateOf(false) }
    if (showLicenseTexts) LicensesSheet(onDismiss = { showLicenseTexts = false })
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.acknowledgments_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.acknowledgments_back))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                text = stringResource(R.string.acknowledgments_app_name),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.acknowledgments_built_with),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = stringResource(R.string.acknowledgments_frameworks_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(12.dp))

            FrameworkRow(stringResource(R.string.acknowledgments_jetpack_compose), stringResource(R.string.acknowledgments_jetpack_compose_desc))
            FrameworkRow(stringResource(R.string.acknowledgments_media3), stringResource(R.string.acknowledgments_media3_desc))
            FrameworkRow(stringResource(R.string.acknowledgments_room), stringResource(R.string.acknowledgments_room_desc))
            FrameworkRow(stringResource(R.string.acknowledgments_hilt), stringResource(R.string.acknowledgments_hilt_desc))
            FrameworkRow(stringResource(R.string.acknowledgments_datastore), stringResource(R.string.acknowledgments_datastore_desc))
            FrameworkRow(stringResource(R.string.acknowledgments_vosk), stringResource(R.string.acknowledgments_vosk_desc))
            FrameworkRow(stringResource(R.string.acknowledgments_location), stringResource(R.string.acknowledgments_location_desc))
            FrameworkRow(stringResource(R.string.acknowledgments_mediacodec), stringResource(R.string.acknowledgments_mediacodec_desc))

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.acknowledgments_models_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(12.dp))
            FrameworkRow("Whisper (OpenAI)", stringResource(R.string.acknowledgments_whisper_desc))
            FrameworkRow("sherpa-onnx, ONNX Runtime", stringResource(R.string.acknowledgments_sherpa_desc))
            FrameworkRow("NVIDIA TitaNet, pyannote", stringResource(R.string.acknowledgments_speaker_desc))
            FrameworkRow("NVIDIA NeMo FastConformer", stringResource(R.string.acknowledgments_nemo_desc))
            FrameworkRow("Figtree, Source Serif 4", stringResource(R.string.acknowledgments_fonts_desc))
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(onClick = { showLicenseTexts = true }) { Text(stringResource(R.string.acknowledgments_view_licenses)) }
        }
    }
}

@Composable
private fun FrameworkRow(name: String, description: String) {
    Column(modifier = Modifier.padding(vertical = 4.dp)) {
        Text(
            text = name,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
    )
}

@Composable
private fun SettingsRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Box(modifier = Modifier.padding(start = 40.dp)) {
            content()
        }
    }
}
