package com.kreativekoala.echonote.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.TranscriptSegment
import com.kreativekoala.echonote.data.model.toJson
import com.kreativekoala.echonote.data.repository.RecordingRepository
import com.kreativekoala.echonote.data.repository.SettingsRepository
import com.kreativekoala.echonote.share.SharedAudio
import com.kreativekoala.echonote.worker.ContributionUploadWorker
import com.kreativekoala.ratingkit.RatingKit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs transcriptions on the application scope, one at a time, and saves the result itself.
 *
 * Before 1.15.22 the run lived in the player's view model, so closing the app with Back (which destroys the activity and
 * clears that view model) cancelled it: no transcript, and no completed or failed event either. Of the transcriptions
 * started by real users in the 28 days to 2026-12-25, about 45 runs on 35 phones ended with neither event.
 * Now leaving the screen or the app does not stop a run, and a run that the system still cut short (the process was
 * killed) is started once more the next time the app is opened ([resumeInterrupted]).
 *
 * The player listens to [outcomes] to update what it shows.
 */
@Singleton
class TranscriptionRunner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val transcriptionService: TranscriptionService,
    private val recordingRepository: RecordingRepository,
    private val settingsRepository: SettingsRepository
) {
    sealed interface Outcome {
        val recordingId: String

        /** [recording] is the saved row (transcript included). [text] may be blank only if the engine said so. */
        data class Done(override val recordingId: String, val recording: Recording, val text: String, val segments: List<TranscriptSegment>) : Outcome

        /** [quiet]: the recording is very quiet; the player offers "Try again with boost". */
        data class Failed(override val recordingId: String, val message: String, val quiet: Boolean) : Outcome
    }

    /** Why a run was started; only feeds analytics. */
    enum class Trigger { MANUAL, AUTO, RESUME }

    private data class Request(val recordingId: String, val boost: Boolean, val trigger: Trigger)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue = ArrayDeque<Request>()
    private val pending = PendingTranscription(PrefsStore(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)))

    private val _runningId = MutableStateFlow<String?>(null)
    /** The recording being transcribed now, or null. */
    val runningId: StateFlow<String?> = _runningId

    /** The finished transcript counts for Play's review ask and for "Enjoying ClearVoice?"; replaced in unit tests. */
    internal var recordSuccess: () -> Unit = {
        RatingKit.recordSuccess(context)
        com.kreativekoala.enjoy.Enjoy.recordSuccess(context, "transcript_ready")
    }

    /** Post the transcription notifications (off in unit tests, which have no Android framework). */
    internal var notify: Boolean = true

    /** Stay quiet for a while after a visible failure; replaced in unit tests. */
    internal var reportError: () -> Unit = { RatingKit.reportError() }

    private val _outcomes = MutableSharedFlow<Outcome>(extraBufferCapacity = 16)
    val outcomes: SharedFlow<Outcome> = _outcomes

    /** Queues a run for [recordingId]; runs at once when nothing else is running. Call on the main thread. */
    fun start(recordingId: String, boost: Boolean = false, trigger: Trigger = Trigger.MANUAL) {
        if (_runningId.value == recordingId || queue.any { it.recordingId == recordingId }) return
        queue.addLast(Request(recordingId, boost, trigger))
        if (_runningId.value == null) runNext()
    }

    fun isQueued(recordingId: String): Boolean = queue.any { it.recordingId == recordingId }

    /**
     * Called when the app is opened: a run the system cut short is started again, once per recording, if the recording is
     * still there without a transcript. Always logs `transcription_interrupted` for it, so the rate is measured.
     */
    fun resumeInterrupted() {
        // The activity came back in the same process (e.g. reopened after Back): the mark belongs to the run still going.
        if (_runningId.value != null) return
        val id = pending.takeInterrupted() ?: return
        Funnel.transcriptionInterrupted()
        scope.launch {
            val rec = try { recordingRepository.getRecordingById(id) } catch (_: Exception) { null } ?: return@launch
            if (!rec.transcript.isNullOrBlank() || !File(rec.fileUri).exists()) return@launch
            Funnel.transcriptionResumed()
            start(id, trigger = Trigger.RESUME)
        }
    }

    /**
     * Whether a run may start without a tap: always when the model is on the phone or on an unmetered network, and on mobile
     * data only for a small first download (the Fast models are 32-50 MB; the Accurate ones 60-375 MB).
     */
    suspend fun mayAutoStart(): Boolean =
        AutoStartPolicy.allows(transcriptionService.pendingDownloadMb(), isMetered())

    private fun isMetered(): Boolean = try {
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.isActiveNetworkMetered ?: true
    } catch (_: Throwable) {
        true
    }

    private fun runNext() {
        val req = queue.removeFirstOrNull() ?: return
        _runningId.value = req.recordingId
        pending.begin(req.recordingId)
        if (notify) TranscriptNotifier.runStarted(context, req.recordingId)
        scope.launch {
            try {
                run(req)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // e.g. the database refused the write; the transcription service reports its own failures
            } finally {
                pending.end()
                _runningId.value = null
                runNext()
                if (notify && _runningId.value == null) TranscriptNotifier.allRunsEnded(context)
            }
        }
    }

    private suspend fun run(req: Request) {
        val rec = try { recordingRepository.getRecordingById(req.recordingId) } catch (_: Exception) { null } ?: return
        Funnel.transcriptionStarted()
        when (val result = transcriptionService.transcribe(rec.fileUri, req.boost)) {
            is TranscriptionResult.Success -> onSuccess(rec, result)
            is TranscriptionResult.Error -> {
                Funnel.transcriptionFailed(result.message)
                if (SharedAudio.isSharedIn(File(rec.fileUri).name)) Funnel.shareTranscriptionFailed(result.message)
                reportError()
                _outcomes.emit(Outcome.Failed(rec.id, result.message, result.quiet))
            }
        }
    }

    private suspend fun onSuccess(rec: Recording, result: TranscriptionResult.Success) {
        Funnel.transcriptionCompleted(result.engine, rec.duration)
        if (SharedAudio.isSharedIn(File(rec.fileUri).name)) Funnel.shareTranscribed()
        clearEdited(rec.id)
        val segJson = if (result.segments.isNotEmpty()) result.segments.toJson() else null
        // Snapshot the live global transcription language onto the recording now, rather than reading it later at upload time.
        val languageAtTranscribeTime = settingsRepository.transcriptionLanguage.first()
        // The latest row, so a rename (or a move to a folder) made while the run went on is kept.
        val latest = try { recordingRepository.getRecordingById(rec.id) } catch (_: Exception) { null } ?: rec
        var saved = latest.copy(
            transcript = result.text,
            transcriptSegmentsJson = segJson,
            contributionLanguage = languageAtTranscribeTime
        )
        recordingRepository.updateRecording(saved)
        // Magic moment: the user now has their finished transcript. The ask happens on the next screen that shows it.
        if (result.text.isNotBlank()) recordSuccess()
        val contributeVoiceData = settingsRepository.contributeVoiceData.first()
        enqueueContributionUpload(saved.id)
        if (settingsRepository.autoCopyTranscript.first()) {
            try {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Transcript", result.text))
            } catch (_: Exception) {}
        }
        // Auto-delete audio. With voice-data contribution on, the upload worker deletes the file once the upload is done or
        // moot (deleting here would race it off the file); the row is marked pendingContribution for that.
        if (settingsRepository.autoDeleteAudioAfterTranscription.first()) {
            if (contributeVoiceData && result.text.isNotBlank()) {
                saved = saved.copy(pendingContribution = true)
                recordingRepository.updateRecording(saved)
            } else {
                withContext(Dispatchers.IO) { try { File(rec.fileUri).delete() } catch (_: Exception) {} }
            }
        }
        if (notify && result.text.isNotBlank()) {
            TranscriptNotifier.transcriptReady(context, saved.id, saved.title, settingsRepository.transcriptReadyNotif.first())
        }
        _outcomes.emit(Outcome.Done(rec.id, saved, result.text, result.segments))
    }

    /** A fresh transcript replaces the user's corrections; the player reads the same set. */
    private fun clearEdited(recordingId: String) {
        val prefs = context.getSharedPreferences(EDITS_PREFS, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(EDITS_KEY, emptySet()).orEmpty().toMutableSet()
        if (ids.remove(recordingId)) prefs.edit().putStringSet(EDITS_KEY, ids).apply()
    }

    // Voice-data contribution: the worker checks the live setting and does nothing unless the user opted in. Wi-Fi only.
    private fun enqueueContributionUpload(recordingId: String) {
        try {
            val request = OneTimeWorkRequestBuilder<ContributionUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .setInputData(Data.Builder().putString(ContributionUploadWorker.KEY_RECORDING_ID, recordingId).build())
                .build()
            WorkManager.getInstance(context).enqueue(request)
        } catch (_: Exception) {}
    }

    private class PrefsStore(private val prefs: android.content.SharedPreferences) : PendingTranscription.Store {
        override fun get(key: String): String? = prefs.getString(key, null)
        override fun put(key: String, value: String?) { prefs.edit().putString(key, value).commit() }
    }

    companion object {
        private const val PREFS = "transcription_runner"
        const val EDITS_PREFS = "transcript_edits"
        const val EDITS_KEY = "edited_ids"
    }
}

/** When a transcription may start on its own after a recording is saved. */
object AutoStartPolicy {
    /** Largest first download started on mobile data without a tap. The common Fast (Vosk) models (32-50 MB) are below it. */
    const val METERED_MAX_DOWNLOAD_MB = 60

    fun allows(pendingDownloadMb: Int, metered: Boolean): Boolean =
        pendingDownloadMb <= 0 || !metered || pendingDownloadMb <= METERED_MAX_DOWNLOAD_MB
}

/**
 * Remembers the run in progress across process death, so the next launch can tell it was cut short. Each recording is
 * resumed at most once: a run that itself takes the process down must not do so again on every launch.
 */
class PendingTranscription(private val store: Store) {
    interface Store {
        fun get(key: String): String?
        fun put(key: String, value: String?)
    }

    fun begin(recordingId: String) = store.put(KEY_PENDING, recordingId)

    fun end() = store.put(KEY_PENDING, null)

    /** The recording whose run was cut short, unless it was already resumed once; clears the mark either way. */
    fun takeInterrupted(): String? {
        val id = store.get(KEY_PENDING) ?: return null
        store.put(KEY_PENDING, null)
        val resumed = store.get(KEY_RESUMED)?.split(',')?.filter { it.isNotBlank() }.orEmpty()
        if (id in resumed) return null
        store.put(KEY_RESUMED, (resumed + id).takeLast(MAX_REMEMBERED).joinToString(","))
        return id
    }

    private companion object {
        const val KEY_PENDING = "pending_id"
        const val KEY_RESUMED = "resumed_ids"
        const val MAX_REMEMBERED = 20
    }
}
