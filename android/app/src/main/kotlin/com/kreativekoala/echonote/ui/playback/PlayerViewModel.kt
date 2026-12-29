package com.kreativekoala.echonote.ui.playback

import com.kreativekoala.echonote.service.Funnel
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.TranscriptSegment
import com.kreativekoala.echonote.data.model.toJson
import com.kreativekoala.echonote.data.model.toTranscriptSegments
import com.kreativekoala.echonote.data.repository.RecordingRepository
import com.kreativekoala.echonote.data.repository.SettingsRepository
import com.kreativekoala.echonote.service.AudioEditorService
import com.kreativekoala.echonote.service.AudioPlayerService
import com.kreativekoala.echonote.service.PlaybackPositionStore
import com.kreativekoala.echonote.service.WaveformCache
import com.kreativekoala.echonote.service.applyParagraphEdit
import com.kreativekoala.echonote.service.transcriptText
import com.kreativekoala.echonote.service.TranscriptionRunner
import com.kreativekoala.echonote.service.TranscriptionService
import com.kreativekoala.echonote.service.summary.SummaryManager
import com.kreativekoala.echonote.service.summary.SummaryUiState
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.util.ExportFormat
import com.kreativekoala.echonote.util.exportFileName
import com.kreativekoala.echonote.util.buildSubtitleCues
import com.kreativekoala.echonote.util.toSrt
import com.kreativekoala.echonote.util.toVtt
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

@HiltViewModel
class PlayerViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val playerService: AudioPlayerService,
    private val recordingRepository: RecordingRepository,
    private val transcriptionService: TranscriptionService,
    private val transcriptionRunner: TranscriptionRunner,
    private val audioEditorService: AudioEditorService,
    private val settingsRepository: SettingsRepository,
    private val summaryManager: SummaryManager,
    private val positionStore: PlaybackPositionStore
) : ViewModel() {

    // A recording played to the end reopens at the start.
    private val clearOnEnd: () -> Unit = { _currentRecording.value?.let { positionStore.clear(it.id) } }

    init { playerService.onPlaybackEnded = clearOnEnd }

    /** Set in [onCleared]: an outcome arriving after that must not bring the player back. */
    private var cleared = false

    /** Remembers where the current recording is, so reopening it resumes there. */
    private fun savePosition() {
        val rec = _currentRecording.value ?: return
        if (_audioMissing.value) return
        positionStore.save(rec.id, currentPositionMs.value, durationMs.value)
    }

    val isPlaying = playerService.isPlaying
    val currentPositionMs = playerService.currentPositionMs
    val durationMs = playerService.durationMs
    val playbackSpeed = playerService.playbackSpeed
    val skipSilence = playerService.skipSilence

    init {
        // Restore the last speed and skip-silence choice; the player clamps the speed to 0.5x..2.0x.
        viewModelScope.launch {
            playerService.setPlaybackSpeed(settingsRepository.playbackSpeed.first())
            playerService.setSkipSilence(settingsRepository.skipSilence.first())
        }
    }

    private val _currentRecording = MutableStateFlow<Recording?>(null)
    val currentRecording: StateFlow<Recording?> = _currentRecording

    private val _waveformSamples = MutableStateFlow(FloatArray(0))
    val waveformSamples: StateFlow<FloatArray> = _waveformSamples

    private val _showPlayback = MutableStateFlow(false)
    val showPlayback: StateFlow<Boolean> = _showPlayback

    // Transcription state
    /** True while the recording on screen is being transcribed (a run for another recording does not count). */
    val isTranscribing: StateFlow<Boolean> = combine(transcriptionService.isTranscribing, transcriptionRunner.runningId, _currentRecording) { busy, runningId, rec ->
        busy && rec != null && runningId == rec.id
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val transcriptionProgress = transcriptionService.progress
    val transcriptionStatus = transcriptionService.statusMessage
    val partialTranscript = transcriptionService.partialTranscript

    private val _transcriptionResult = MutableStateFlow<String?>(null)
    val transcriptionResult: StateFlow<String?> = _transcriptionResult

    private val _transcriptionError = MutableStateFlow<String?>(null)
    val transcriptionError: StateFlow<String?> = _transcriptionError
    /** The error is "this recording is very quiet": the card offers "Try again with boost". */
    private val _transcriptionQuiet = MutableStateFlow(false)
    val transcriptionQuiet: StateFlow<Boolean> = _transcriptionQuiet
    /** The same file failed twice with one engine: the card offers this other one (null: no offer). */
    private val _transcriptionOffer = MutableStateFlow<com.kreativekoala.echonote.data.model.TranscriptionEngine?>(null)
    val transcriptionOffer: StateFlow<com.kreativekoala.echonote.data.model.TranscriptionEngine?> = _transcriptionOffer

    private val _transcriptSegments = MutableStateFlow<List<TranscriptSegment>>(emptyList())
    val transcriptSegments: StateFlow<List<TranscriptSegment>> = _transcriptSegments

    // Recordings whose transcript the user has corrected by hand; re-transcribing would overwrite it.
    private val editedPrefs = context.getSharedPreferences(TranscriptionRunner.EDITS_PREFS, Context.MODE_PRIVATE)
    private val _hasEdits = MutableStateFlow(false)
    val hasEdits: StateFlow<Boolean> = _hasEdits

    init {
        viewModelScope.launch { transcriptionRunner.outcomes.collect { onTranscriptionOutcome(it) } }
    }

    val activeSegmentIndex: StateFlow<Int> = currentPositionMs.map { posMs ->
        val segs = _transcriptSegments.value
        if (segs.isEmpty()) return@map -1
        var active = -1
        for (i in segs.indices) {
            if (posMs >= segs[i].startMs) active = i
            else break
        }
        active
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), -1)

    // Counts transcripts finished while this view model lives, so a screen that is already up can re-check for a rating ask.
    private val _finishedTranscripts = MutableStateFlow(0)
    val finishedTranscripts: StateFlow<Int> = _finishedTranscripts

    // Trim state
    private val _isTrimming = MutableStateFlow(false)
    val isTrimming: StateFlow<Boolean> = _isTrimming

    private val _trimStart = MutableStateFlow(0f)
    val trimStart: StateFlow<Float> = _trimStart

    private val _trimEnd = MutableStateFlow(1f)
    val trimEnd: StateFlow<Float> = _trimEnd

    private val _showTrimMode = MutableStateFlow(false)
    val showTrimMode: StateFlow<Boolean> = _showTrimMode

    // Summary ("Key points") state; see SummaryManager. Stored beside the app data, not in Room.
    private val _summaryState = MutableStateFlow<SummaryUiState>(SummaryUiState.None)
    val summaryState: StateFlow<SummaryUiState> = _summaryState

    private fun loadStoredSummary(recording: Recording) {
        _summaryState.value = SummaryUiState.None
        viewModelScope.launch {
            val state = summaryManager.loadStored(recording.id, recording.transcript)
            if (_currentRecording.value?.id == recording.id) _summaryState.value = state
        }
    }

    fun summarize() {
        val rec = _currentRecording.value ?: return
        val text = _transcriptionResult.value?.takeIf { it.isNotBlank() } ?: return
        if (_summaryState.value == SummaryUiState.Working) return
        _summaryState.value = SummaryUiState.Working
        val segments = _transcriptSegments.value
        viewModelScope.launch {
            val language = rec.contributionLanguage ?: settingsRepository.transcriptionLanguage.first()
            val state = try {
                summaryManager.generate(rec.id, text, language, segments)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.kreativekoala.echonote.util.UiFeedback.failure(context, R.string.feedback_summary_failed, com.kreativekoala.echonote.diagnostics.ReportFlow.PLAYBACK_SUMMARY, com.kreativekoala.echonote.diagnostics.ReportReason.EXCEPTION, e) // the card went back to its button with no word before
                SummaryUiState.None
            }
            if (_currentRecording.value?.id == rec.id) _summaryState.value = state
        }
    }

    /** Time (ms) a Find/Ask result asked the transcript to scroll to; cleared by [consumeFocus]. */
    private val _focusMs = MutableStateFlow<Long?>(null)
    val focusMs: StateFlow<Long?> = _focusMs

    private val _audioMissing = MutableStateFlow(false)
    /** True when the recording's audio file is gone (deleted after transcription), so only the text can be shown. */
    val audioMissing: StateFlow<Boolean> = _audioMissing

    fun consumeFocus() { _focusMs.value = null }

    /** Loads a recording by id and starts it at [startMs]; calls [onReady] once it is loaded (main thread). */
    fun openRecordingAt(recordingId: String, startMs: Long?, autoPlay: Boolean = true, onReady: () -> Unit) {
        viewModelScope.launch {
            val rec = recordingRepository.getRecordingById(recordingId)
            if (rec == null) {
                // A Find result or a notification for a recording that was deleted since: say so instead of doing nothing.
                com.kreativekoala.echonote.util.UiFeedback.show(context, R.string.feedback_recording_gone) // deleted by the person: not an app failure
                return@launch
            }
            loadRecording(rec, startMs, autoPlay)
            onReady()
        }
    }

    fun loadRecording(recording: Recording, focusMs: Long? = null, autoPlay: Boolean = true) {
        savePosition() // the recording being switched away from, if any
        _audioMissing.value = !File(recording.fileUri).exists()
        _focusMs.value = focusMs
        _currentRecording.value = recording
        loadStoredSummary(recording)
        _showPlayback.value = true
        _transcriptionResult.value = recording.transcript
        _transcriptSegments.value = recording.transcriptSegmentsJson?.toTranscriptSegments() ?: emptyList()
        _hasEdits.value = editedPrefs.getStringSet(KEY_EDITED, emptySet())?.contains(recording.id) == true
        _showTrimMode.value = false
        _trimStart.value = 0f
        _trimEnd.value = 1f
        // A Find/Ask focus wins; otherwise resume where the user left off.
        playerService.play(recording.fileUri, autoPlay = autoPlay, startPositionMs = focusMs ?: positionStore.get(recording.id) ?: 0L)

        viewModelScope.launch(Dispatchers.IO) {
            _waveformSamples.value = cachedWaveform(recording.id, recording.fileUri)
        }
    }

    private val waveformCache by lazy { WaveformCache(File(context.cacheDir, "waveforms")) }

    /** Decodes the waveform only when the audio file changed since it was last computed. Call off the main thread. */
    private fun cachedWaveform(recordingId: String, fileUri: String): FloatArray =
        waveformCache.getOrCompute(recordingId, File(fileUri)) { playerService.generateWaveformData(fileUri) }

    fun togglePlayPause() {
        if (isPlaying.value) savePosition()
        playerService.togglePlayPause()
    }

    /** Pauses the recording's audio, e.g. when Listen starts so the two voices never overlap. */
    fun pausePlayback() {
        if (isPlaying.value) savePosition()
        playerService.pause()
    }

    /** Language Listen should speak when a recording carries none of its own: the transcription language setting. */
    val speechLocale: StateFlow<java.util.Locale> = settingsRepository.transcriptionLanguage
        .map { java.util.Locale.forLanguageTag(it.bcp47Tag) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, java.util.Locale.getDefault())

    fun seekTo(positionMs: Long) = playerService.seekTo(positionMs)

    fun seekToProgress(progress: Float) = playerService.seekToProgress(progress)

    fun skipForward() = playerService.skipForward()

    fun skipBackward() = playerService.skipBackward()

    fun increaseSpeed() = setSpeed(playerService.playbackSpeed.value + 0.25f)

    fun decreaseSpeed() = setSpeed(playerService.playbackSpeed.value - 0.25f)

    fun setSpeed(speed: Float) {
        playerService.setPlaybackSpeed(speed)
        val stored = playerService.playbackSpeed.value
        viewModelScope.launch { settingsRepository.setPlaybackSpeed(stored) }
    }

    fun toggleSkipSilence() {
        val enabled = !playerService.skipSilence.value
        playerService.setSkipSilence(enabled)
        viewModelScope.launch { settingsRepository.setSkipSilence(enabled) }
    }

    fun stop() {
        savePosition()
        playerService.stop()
        _showPlayback.value = false
    }

    fun dismiss() {
        savePosition()
        playerService.release()
        _showPlayback.value = false
        _currentRecording.value = null
        _waveformSamples.value = FloatArray(0)
        _transcriptionResult.value = null
        _transcriptionError.value = null
        _showTrimMode.value = false
        _summaryState.value = SummaryUiState.None
    }

    // Transcription. The run itself lives in [TranscriptionRunner] (application scope), so leaving this screen or the app does
    // not stop it; this view model only shows its progress and outcome for the recording on screen.
    fun transcribe(boost: Boolean = false) = startTranscription(boost, TranscriptionRunner.Trigger.MANUAL)

    /** The error card's offer: run the other engine once (Settings stay as they are). */
    fun transcribeWithOffer() {
        val engine = _transcriptionOffer.value ?: return
        Funnel.transcriptionEngineOffer(engine.name.lowercase(), tapped = true)
        startTranscription(boost = false, trigger = TranscriptionRunner.Trigger.MANUAL, engine = engine)
    }

    /**
     * Right after a recording is saved: starts its transcription without a tap, unless it already has text or the first model
     * download is too big for mobile data (then the usual "Transcribe" prompt stays). See [TranscriptionRunner.mayAutoStart].
     */
    fun autoTranscribe() {
        val rec = _currentRecording.value ?: return
        if (!rec.transcript.isNullOrBlank()) return
        viewModelScope.launch {
            if (!transcriptionRunner.mayAutoStart()) return@launch
            if (_currentRecording.value?.id != rec.id) return@launch
            Funnel.transcriptionAutoStarted()
            startTranscription(boost = false, trigger = TranscriptionRunner.Trigger.AUTO)
        }
    }

    private fun startTranscription(
        boost: Boolean,
        trigger: TranscriptionRunner.Trigger,
        engine: com.kreativekoala.echonote.data.model.TranscriptionEngine? = null
    ) {
        val rec = _currentRecording.value ?: return
        if (transcriptionRunner.runningId.value == rec.id) return
        _transcriptionError.value = null
        _transcriptionQuiet.value = false
        _transcriptionOffer.value = null
        if (transcriptionRunner.runningId.value == null) savePosition() // transcription releases the player
        transcriptionRunner.start(rec.id, boost, trigger, engine)
    }

    private fun onTranscriptionOutcome(outcome: TranscriptionRunner.Outcome) {
        if (cleared || _currentRecording.value?.id != outcome.recordingId) return
        when (outcome) {
            is TranscriptionRunner.Outcome.Done -> {
                _transcriptionResult.value = outcome.text
                _transcriptSegments.value = outcome.segments
                _transcriptionError.value = null
                _transcriptionQuiet.value = false
                _transcriptionOffer.value = null
                _hasEdits.value = false
                _currentRecording.value = outcome.recording
                loadStoredSummary(outcome.recording) // marks an existing summary as out of date
                if (outcome.text.isNotBlank()) _finishedTranscripts.value++
            }
            is TranscriptionRunner.Outcome.Failed -> {
                _transcriptionError.value = outcome.message
                _transcriptionQuiet.value = outcome.quiet
                _transcriptionOffer.value = outcome.offer
            }
        }
        // Transcription releases the player to free the decoder; bring it back, paused, unless the user left this
        // recording or the audio was auto-deleted.
        val fileUri = outcome.let { (it as? TranscriptionRunner.Outcome.Done)?.recording?.fileUri } ?: _currentRecording.value?.fileUri
        if (_showPlayback.value && fileUri != null && File(fileUri).exists()) {
            playerService.play(fileUri, autoPlay = false, startPositionMs = positionStore.get(outcome.recordingId) ?: 0L)
        }
    }

    /**
     * Replaces words [first] until [end] with [text], keeping timings usable, and saves both the word list
     * and the plain transcript. Returns false (and changes nothing) when the text is blank or the range is stale.
     */
    fun editParagraph(first: Int, end: Int, text: String): Boolean {
        val rec = _currentRecording.value ?: return EditorEvents.rejected(EditorEvents.PARAGRAPH)
        if (transcriptionService.isTranscribing.value) return EditorEvents.rejected(EditorEvents.PARAGRAPH)
        val edited = applyParagraphEdit(_transcriptSegments.value, first, end, text) ?: return EditorEvents.rejected(EditorEvents.PARAGRAPH)
        saveEdit(rec, transcriptText(edited), edited, EditorEvents.PARAGRAPH)
        return true
    }

    /** Edits the plain text of an older recording that has no word timings. Returns false when blank. */
    fun editPlainTranscript(text: String): Boolean {
        val rec = _currentRecording.value ?: return EditorEvents.rejected(EditorEvents.PLAIN)
        if (transcriptionService.isTranscribing.value || text.isBlank()) return EditorEvents.rejected(EditorEvents.PLAIN)
        saveEdit(rec, text.trim(), emptyList(), EditorEvents.PLAIN)
        return true
    }

    private fun saveEdit(rec: Recording, text: String, segments: List<TranscriptSegment>, kind: String) {
        _transcriptionResult.value = text
        _transcriptSegments.value = segments
        val updated = rec.copy(
            transcript = text,
            transcriptSegmentsJson = if (segments.isNotEmpty()) segments.toJson() else rec.transcriptSegmentsJson,
            dateModified = System.currentTimeMillis()
        )
        _currentRecording.value = updated
        setEdited(rec.id, true)
        viewModelScope.launch(Dispatchers.IO) { EditorEvents.write(kind) { recordingRepository.updateRecording(updated) } }
    }

    private fun setEdited(recordingId: String, edited: Boolean) {
        val ids = editedPrefs.getStringSet(KEY_EDITED, emptySet()).orEmpty().toMutableSet()
        if (edited) ids.add(recordingId) else ids.remove(recordingId)
        editedPrefs.edit().putStringSet(KEY_EDITED, ids).apply()
        if (_currentRecording.value?.id == recordingId) _hasEdits.value = edited
    }

    fun clearTranscriptionError() {
        _transcriptionError.value = null
    }

    fun isTranscriptionAvailable(): Boolean = transcriptionService.isAvailable()

    // Trim
    fun toggleTrimMode() {
        _showTrimMode.value = !_showTrimMode.value
        if (_showTrimMode.value) {
            _trimStart.value = 0f
            _trimEnd.value = 1f
        }
    }

    fun setTrimRange(start: Float, end: Float) {
        val safeStart = start.coerceIn(0f, 1f)
        val safeEnd = end.coerceIn(0f, 1f)
        if (safeStart < safeEnd) {
            _trimStart.value = safeStart
            _trimEnd.value = safeEnd
        }
    }

    fun performTrim() {
        val rec = _currentRecording.value ?: return
        val duration = durationMs.value
        if (duration <= 0) { com.kreativekoala.echonote.util.UiFeedback.failure(context, R.string.feedback_trim_failed, com.kreativekoala.echonote.diagnostics.ReportFlow.PLAYBACK_TRIM, com.kreativekoala.echonote.diagnostics.ReportReason.NO_AUDIO); return }

        _isTrimming.value = true

        viewModelScope.launch {
            val startMs = (_trimStart.value * duration).toLong()
            val endMs = (_trimEnd.value * duration).toLong()

            val inputFile = File(rec.fileUri)
            val ext = inputFile.extension
            val outputFile = File(
                inputFile.parentFile,
                "${inputFile.nameWithoutExtension}_trimmed.$ext"
            )

            // Trim on IO thread
            val success = withContext(Dispatchers.IO) {
                audioEditorService.trimAudio(
                    inputUri = rec.fileUri,
                    outputUri = outputFile.absolutePath,
                    startTimeMs = startMs,
                    endTimeMs = endMs
                )
            }

            if (success) {
                // Stop playback on main thread (ExoPlayer requirement)
                playerService.stop()

                // File operations on IO thread
                withContext(Dispatchers.IO) {
                    inputFile.delete()
                    outputFile.renameTo(inputFile)
                }

                // Update recording metadata
                val newDuration = endMs - startMs
                val newSize = withContext(Dispatchers.IO) { inputFile.length() }
                val updated = rec.copy(
                    duration = newDuration,
                    fileSize = newSize,
                    dateModified = System.currentTimeMillis()
                )
                withContext(Dispatchers.IO) {
                    recordingRepository.updateRecording(updated)
                }
                _currentRecording.value = updated

                // Reload on main thread, waveform generation on IO
                playerService.play(rec.fileUri)
                val waveform = withContext(Dispatchers.IO) {
                    cachedWaveform(rec.id, rec.fileUri)
                }
                _waveformSamples.value = waveform
            } else {
                // trimAudio failed before touching the original: it used to close trim mode with no word.
                com.kreativekoala.echonote.util.UiFeedback.failure(context, R.string.feedback_trim_failed, com.kreativekoala.echonote.diagnostics.ReportFlow.PLAYBACK_TRIM, com.kreativekoala.echonote.diagnostics.ReportReason.SETUP_FAILED)
            }

            _isTrimming.value = false
            _showTrimMode.value = false
        }
    }

    fun exportTranscript(format: ExportFormat, context: Context) {
        val text = _transcriptionResult.value ?: return
        val rec = _currentRecording.value ?: return
        val duration = durationMs.value.takeIf { it > 0 } ?: 1L
        // Recordings transcribed before word timings were stored fall back to even spacing.
        val timedCues = _transcriptSegments.value.takeIf { it.isNotEmpty() }?.let { buildSubtitleCues(it) }

        viewModelScope.launch(Dispatchers.IO) { try {
            val (ext, content) = when (format) {
                is ExportFormat.TXT -> Pair("txt", text)
                is ExportFormat.SRT -> Pair("srt", timedCues?.toSrt() ?: buildSrt(text, duration))
                is ExportFormat.VTT -> Pair("vtt", timedCues?.toVtt() ?: buildVtt(text, duration))
            }
            // One folder per recording under cacheDir (covered by file_paths.xml) so names never clash.
            val outDir = File(context.cacheDir, "exports/${rec.id}").apply { mkdirs() }
            val outFile = File(outDir, exportFileName(rec.title, ext))
            outFile.writeText(content)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, context.getString(R.string.transcript_share_chooser))
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            Funnel.shared("transcript")
            com.kreativekoala.echonote.util.UiFeedback.startActivity(context, chooser)
        } catch (e: Exception) {
            // Disk full or the cache folder unwritable: this used to crash the app.
            com.kreativekoala.echonote.util.UiFeedback.failure(context, R.string.feedback_share_failed, com.kreativekoala.echonote.diagnostics.ReportFlow.SHARE_EXPORT, com.kreativekoala.echonote.diagnostics.ReportReason.STORAGE_ERROR, e)
        } }
    }

    private fun buildSrt(text: String, durationMs: Long): String {
        val sentences = text.split(Regex("(?<=[.?!])\\s+")).filter { it.isNotBlank() }
        if (sentences.isEmpty()) return ""
        val segDuration = durationMs / sentences.size
        val sb = StringBuilder()
        sentences.forEachIndexed { i, sentence ->
            val start = i * segDuration
            val end = start + segDuration
            sb.appendLine(i + 1)
            sb.appendLine("${formatSrtTime(start)} --> ${formatSrtTime(end)}")
            sb.appendLine(sentence.trim())
            sb.appendLine()
        }
        return sb.toString()
    }

    private fun buildVtt(text: String, durationMs: Long): String {
        val sentences = text.split(Regex("(?<=[.?!])\\s+")).filter { it.isNotBlank() }
        if (sentences.isEmpty()) return "WEBVTT\n"
        val segDuration = durationMs / sentences.size
        val sb = StringBuilder("WEBVTT\n\n")
        sentences.forEachIndexed { i, sentence ->
            val start = i * segDuration
            val end = start + segDuration
            sb.appendLine("${formatVttTime(start)} --> ${formatVttTime(end)}")
            sb.appendLine(sentence.trim())
            sb.appendLine()
        }
        return sb.toString()
    }

    private fun formatSrtTime(ms: Long): String {
        val h = ms / 3600000
        val m = (ms % 3600000) / 60000
        val s = (ms % 60000) / 1000
        val millis = ms % 1000
        return "%02d:%02d:%02d,%03d".format(h, m, s, millis)
    }

    private fun formatVttTime(ms: Long): String {
        val h = ms / 3600000
        val m = (ms % 3600000) / 60000
        val s = (ms % 60000) / 1000
        val millis = ms % 1000
        return "%02d:%02d:%02d.%03d".format(h, m, s, millis)
    }

    private companion object {
        const val KEY_EDITED = TranscriptionRunner.EDITS_KEY
    }

    override fun onCleared() {
        cleared = true
        super.onCleared()
        savePosition()
        if (playerService.onPlaybackEnded === clearOnEnd) playerService.onPlaybackEnded = null
        playerService.release()
    }
}
