package com.kreativekoala.echonote.ui.recording

import com.kreativekoala.echonote.util.DateFormatting
import com.kreativekoala.echonote.service.Funnel
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.data.model.AudioFormat
import com.kreativekoala.echonote.data.model.Bookmark
import com.kreativekoala.echonote.data.repository.RecordingRepository
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.RecordingQuality
import com.kreativekoala.echonote.data.repository.LiveTranscriptSettings
import com.kreativekoala.echonote.data.repository.SettingsRepository
import com.kreativekoala.echonote.service.LiveTranscriber
import com.kreativekoala.echonote.service.AudioRecorderService
import com.kreativekoala.echonote.service.LocationService
import com.kreativekoala.echonote.recovery.RecordingJournal
import com.kreativekoala.echonote.service.ForegroundStart
import com.kreativekoala.echonote.service.RecordingForegroundService
import com.kreativekoala.echonote.feedback.ActionTrail
import com.kreativekoala.enjoy.SessionTrail
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

private const val PREFS_REVIEW = "review_prefs"
private const val KEY_BATTERY_OPT_SHOWN = "battery_opt_shown"

@HiltViewModel
class RecordingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val recorderService: AudioRecorderService,
    private val locationService: LocationService,
    private val settingsRepository: SettingsRepository,
    private val liveTranscriber: LiveTranscriber,
    private val liveSettings: LiveTranscriptSettings,
    private val journal: RecordingJournal,
    private val recordingRepository: RecordingRepository
) : ViewModel() {

    val isRecording = recorderService.isRecording
    val isPaused = recorderService.isPaused
    val currentAmplitude = recorderService.currentAmplitude
    val elapsedTimeMs = recorderService.elapsedTimeMs
    val meterLevels = recorderService.meterLevels

    /** Live transcript (Settings switch; ON for fresh installs of 1.15.30+). Everything here is best-effort and never affects recording. */
    val liveEnabled: StateFlow<Boolean> = liveSettings.enabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val liveState = liveTranscriber.state

    private val _selectedFormat = MutableStateFlow(AudioFormat.COMPRESSED)
    val selectedFormat: StateFlow<AudioFormat> = _selectedFormat

    private val _selectedQuality = MutableStateFlow(RecordingQuality.HIGH)
    val selectedQuality: StateFlow<RecordingQuality> = _selectedQuality

    private val _isStereo = MutableStateFlow(false)
    val isStereo: StateFlow<Boolean> = _isStereo

    private var autoLocationEnabled = false

    /** Emitted when startRecording() returns null (permission/hardware error). */
    private val _showPermissionError = MutableStateFlow(false)
    val showPermissionError: StateFlow<Boolean> = _showPermissionError

    /** Show a Xiaomi/MIUI battery optimization prompt. */
    private val _showBatteryOptPrompt = MutableStateFlow(false)
    val showBatteryOptPrompt: StateFlow<Boolean> = _showBatteryOptPrompt

    init {
        // Same as tapping Stop: what was written so far is kept, and the screen stops claiming to record.
        recorderService.onRecorderDied = { stopRecording() }
        viewModelScope.launch {
            _selectedFormat.value = settingsRepository.defaultFormat.first()
            _selectedQuality.value = settingsRepository.defaultQuality.first()
            _isStereo.value = settingsRepository.stereoDefault.first()
            autoLocationEnabled = settingsRepository.autoLocation.first()
        }
        maybeShowBatteryOptPrompt()
    }

    private val _showSaveDialog = MutableStateFlow(false)
    val showSaveDialog: StateFlow<Boolean> = _showSaveDialog

    private val _recordingTitle = MutableStateFlow("")
    val recordingTitle: StateFlow<String> = _recordingTitle

    private var pendingResult: AudioRecorderService.RecordingResult? = null
    private var pendingLocationName: String? = null
    /** The stopped recording already ended as a failure in [SessionTrail] (write error, empty file), so save or discard adds nothing. */
    private var pendingTrailDone = false

    fun startRecording() {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault())
        val fileName = "Recording_${dateFormat.format(Date())}"

        val defaultTitle = DateFormatting.formatDateTime(System.currentTimeMillis())
        _recordingTitle.value = defaultTitle

        val filePath = recorderService.startRecording(
            fileName = fileName,
            format = _selectedFormat.value,
            quality = _selectedQuality.value,
            isStereo = _isStereo.value,
            gain = _gain.value
        )

        if (filePath == null) {
            // Recording failed — likely a permission issue
            _showPermissionError.value = true
            return
        }

        // The row goes into the database now, not at Save, so a crash or kill from here on cannot lose the recording.
        journal.begin(
            filePath = filePath,
            title = defaultTitle,
            format = _selectedFormat.value,
            quality = _selectedQuality.value,
            isStereo = _isStereo.value,
            elapsedMs = { recorderService.elapsedTimeMs.value }
        )

        _bookmarkCount.value = 0
        Funnel.recordingStarted()

        // Start foreground service so recording survives screen lock
        val serviceIntent = RecordingForegroundService.startIntent(context)
        // A refusal by the system (app not allowed to start a foreground service) must not crash a recording that is running.
        ForegroundStart.attempt {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        }

        startLiveTranscript()

        if (autoLocationEnabled) {
            viewModelScope.launch {
                pendingLocationName = locationService.getCurrentLocationName()
                if (pendingLocationName != null) {
                    _recordingTitle.value = pendingLocationName!!
                }
            }
        }
    }

    /** The microphone question was answered No: same dialog as a failed start, with its way back to Settings. */
    fun showMicDenied() {
        _showPermissionError.value = true
    }

    fun dismissPermissionError() {
        _showPermissionError.value = false
    }

    /** Runs after the recorder is already recording. Any failure here is swallowed. */
    private fun startLiveTranscript() {
        viewModelScope.launch {
            try {
                if (!liveSettings.enabled.first()) return@launch
                val language = settingsRepository.transcriptionLanguage.first()
                // The user may have stopped while the settings were being read.
                if (!recorderService.isRecording.value) return@launch
                liveTranscriber.start(language) { recorderService.isSilencedBySystem() }
                if (recorderService.isPaused.value) liveTranscriber.setPaused(true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {}
        }
    }

    fun pauseRecording() {
        recorderService.pauseRecording()
        liveTranscriber.setPaused(true)
    }

    fun resumeRecording() {
        recorderService.resumeRecording()
        liveTranscriber.setPaused(false)
    }

    /** Bookmarks added to the recording in progress. */
    private val _bookmarkCount = MutableStateFlow(0)
    val bookmarkCount: StateFlow<Int> = _bookmarkCount

    /** Marks the current position of the recording in progress. Does nothing when no recording row is active. */
    fun addBookmark() {
        val id = journal.currentId ?: return
        val bookmark = Bookmark(recordingId = id, timestamp = recorderService.elapsedTimeMs.value)
        viewModelScope.launch {
            try {
                recordingRepository.addBookmark(bookmark)
                if (journal.currentId == id) _bookmarkCount.value += 1
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {} // e.g. the row was discarded meanwhile; a bookmark must never affect recording
        }
    }

    override fun onCleared() {
        liveTranscriber.stop()
        super.onCleared()
    }

    fun stopRecording() {
        liveTranscriber.stop()
        pendingResult = recorderService.stopRecording()
        // Stop the foreground service
        context.stopService(RecordingForegroundService.startIntent(context))
        val result = pendingResult
        if (result != null) {
            // Finished and in the list before the name dialog opens; the dialog only renames it.
            journal.complete(result.durationMs, result.fileSize)
            val code = recorderService.failureCode
            pendingTrailDone = code != null
            if (code != null) SessionTrail.record(ActionTrail.RECORD, SessionTrail.FAILED, 0L, code)
            _showSaveDialog.value = true
        } else {
            journal.interrupted()
        }
    }

    /** [onSaved] gets the saved recording's id once it is in the database (main thread), so it can be opened and transcribed. */
    fun saveRecording(onSaved: (String) -> Unit = {}) {
        val result = pendingResult ?: return
        val title = _recordingTitle.value.ifBlank { context.getString(R.string.recording_new_default_title) }

        viewModelScope.launch {
            val recording = Recording(
                title = title,
                fileUri = result.filePath,
                duration = result.durationMs,
                fileSize = result.fileSize,
                audioFormat = _selectedFormat.value,
                quality = _selectedQuality.value,
                isStereo = _isStereo.value,
                locationName = pendingLocationName
            )
            // Renames the row written at start; inserts it only if that write never landed.
            val saved = journal.name(recording, title, pendingLocationName)
            Funnel.recordingCompleted(result.durationMs)
            // A saved recording is a finished action for "Enjoying ClearVoice Recorder?" (never for the review ask, which waits
            // for a transcript). Offered on the calm recordings list once the recording sheet has closed.
            com.kreativekoala.enjoy.Enjoy.recordSuccess(context, "recording_saved")
            com.kreativekoala.update.InAppUpdate.noteCalmMoment() // Play's update dialog: next calm list, never while recording
            if (!pendingTrailDone) SessionTrail.record(ActionTrail.RECORD, SessionTrail.OK, 0L)
            _showSaveDialog.value = false
            pendingResult = null
            pendingLocationName = null
            onSaved(saved.await())
        }
    }

    fun discardRecording() {
        pendingResult?.let { result ->
            java.io.File(result.filePath).delete()
            if (!pendingTrailDone) SessionTrail.record(ActionTrail.RECORD, SessionTrail.CANCELLED, 0L)
        }
        journal.discard()
        pendingResult = null
        pendingLocationName = null
        _showSaveDialog.value = false
    }

    fun cancelRecording() {
        if (recorderService.isRecording.value) {
            SessionTrail.record(ActionTrail.RECORD, SessionTrail.CANCELLED, 0L)
        }
        liveTranscriber.stop()
        recorderService.cancelRecording()
        journal.discard()
        context.stopService(RecordingForegroundService.startIntent(context))
    }

    private val _gain = MutableStateFlow(1.0f)
    val gain: StateFlow<Float> = _gain

    val soundEffectsEnabled: StateFlow<Boolean> = settingsRepository.soundEffectsEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val hapticFeedbackEnabled: StateFlow<Boolean> = settingsRepository.hapticFeedbackEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    fun setGain(v: Float) { _gain.value = v.coerceIn(0.5f, 2.0f) }
    fun setTitle(title: String) { _recordingTitle.value = title }
    fun setFormat(format: AudioFormat) { _selectedFormat.value = format }
    fun setQuality(quality: RecordingQuality) { _selectedQuality.value = quality }
    fun setStereo(stereo: Boolean) { _isStereo.value = stereo }

    fun dismissBatteryOptPrompt() {
        _showBatteryOptPrompt.value = false
        context.getSharedPreferences(PREFS_REVIEW, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_BATTERY_OPT_SHOWN, true).apply()
    }

    fun openBatteryOptSettings() {
        dismissBatteryOptPrompt()
        // The direct request, then the battery list, then the app's own page; with none of them (some OEM builds) say so
        // instead of closing the prompt with nothing happening (unresponsive-tap audit round 2, 2026-12-29).
        val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        val opened = listOf(request, list).any { intent ->
            try { context.startActivity(intent); true } catch (_: Exception) { false }
        }
        if (!opened) com.kreativekoala.echonote.util.UiFeedback.startActivity(context, details)
    }

    private fun maybeShowBatteryOptPrompt() {
        val prefs = context.getSharedPreferences(PREFS_REVIEW, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_OPT_SHOWN, false)) return

        val manufacturer = Build.MANUFACTURER.lowercase(Locale.ROOT)
        if (manufacturer == "xiaomi" || manufacturer == "redmi") {
            // Also check if we're already excluded from battery optimization
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(context.packageName)) {
                _showBatteryOptPrompt.value = true
            } else {
                // Already excluded, mark as shown so we don't ask again
                prefs.edit().putBoolean(KEY_BATTERY_OPT_SHOWN, true).apply()
            }
        }
    }
}
