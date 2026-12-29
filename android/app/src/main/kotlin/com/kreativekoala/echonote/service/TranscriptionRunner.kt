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
import com.kreativekoala.echonote.data.model.TranscriptionEngine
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

        /**
         * [quiet]: the recording is very quiet; the player offers "Try again with boost". [offer]: the same file failed
         * [RepeatGuard.LIMIT] times with one engine, so the player offers the other one (null when there is none left).
         */
        data class Failed(override val recordingId: String, val message: String, val quiet: Boolean, val offer: TranscriptionEngine? = null) : Outcome
    }

    /** Why a run was started; only feeds analytics. */
    enum class Trigger { MANUAL, AUTO, RESUME }

    /** [engine]: a quality chosen for this run (the error card's offer); null = Settings, subject to [RepeatGuard]. */
    private data class Request(val recordingId: String, val boost: Boolean, val trigger: Trigger, val engine: TranscriptionEngine? = null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue = ArrayDeque<Request>()
    private val pending = PendingTranscription(PrefsStore(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)))
    internal var repeats = RepeatGuard(PrefsStore(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)))

    private val _runningId = MutableStateFlow<String?>(null)
    /** The recording being transcribed now, or null. */
    val runningId: StateFlow<String?> = _runningId

    /** The finished transcript counts for Play's review ask and for "Enjoying ClearVoice?"; replaced in unit tests. */
    internal var recordSuccess: () -> Unit = {
        RatingKit.recordSuccess(context)
        com.kreativekoala.enjoy.Enjoy.recordSuccess(context, "transcript_ready")
        com.kreativekoala.update.InAppUpdate.noteCalmMoment() // Play's update dialog: next calm list, never here
    }

    /** Post the transcription notifications (off in unit tests, which have no Android framework). */
    internal var notify: Boolean = true

    /** Stay quiet for a while after a visible failure; replaced in unit tests. */
    internal var reportError: () -> Unit = { RatingKit.reportError() }

    private val _outcomes = MutableSharedFlow<Outcome>(extraBufferCapacity = 16)
    val outcomes: SharedFlow<Outcome> = _outcomes

    /** Queues a run for [recordingId]; runs at once when nothing else is running. Call on the main thread. */
    fun start(recordingId: String, boost: Boolean = false, trigger: Trigger = Trigger.MANUAL, engine: TranscriptionEngine? = null) {
        if (_runningId.value == recordingId || queue.any { it.recordingId == recordingId }) return
        queue.addLast(Request(recordingId, boost, trigger, engine))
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
        val language = transcriptionService.languageKey()
        val preferred = transcriptionService.effectiveEngine(req.engine)
        var engine = preferred
        // Up to 1.15.25 one person re-ran the same failing file 38 times. A file that failed LIMIT times with one engine is not
        // run with it again: the other engine runs instead, and once both have failed the last failure is shown without a run.
        if (req.engine == null && repeats.exhausted(rec.id, preferred, language, req.boost)) {
            val other = transcriptionService.otherEngine(preferred)
            if (other != null && !repeats.exhausted(rec.id, other, language, req.boost)) {
                engine = other
            } else {
                Funnel.transcriptionRepeatStopped()
                // A very quiet file can still be tried with boost (boosted runs are counted separately), so keep that button.
                val quiet = !req.boost && repeats.lastQuiet(rec.id)
                _outcomes.emit(Outcome.Failed(rec.id, repeats.lastMessage(rec.id) ?: context.getString(com.kreativekoala.echonote.R.string.err_no_speech), quiet = quiet))
                return
            }
        }
        Funnel.transcriptionStarted()
        // "transcribe" in SessionTrail (feedback/ActionTrail.kt): ok, failed with the result's fixed code, or cancelled. Memory only.
        val trail = com.kreativekoala.enjoy.SessionTrail.start(com.kreativekoala.echonote.feedback.ActionTrail.TRANSCRIBE)
        val result = try {
            transcriptionService.transcribe(rec.fileUri, req.boost, engine)
        } catch (e: kotlinx.coroutines.CancellationException) {
            trail.cancelled()
            throw e
        }
        com.kreativekoala.echonote.feedback.ActionTrail.transcription(trail, result)
        when (result) {
            is TranscriptionResult.Success -> {
                repeats.clear(rec.id)
                onSuccess(rec, result)
            }
            is TranscriptionResult.Error -> {
                Funnel.transcriptionFailed(result.message, result.code)
                if (SharedAudio.isSharedIn(File(rec.fileUri).name)) Funnel.shareTranscriptionFailed(result.message, result.code)
                reportError()
                if (result.content) repeats.recordFailure(rec.id, engine, language, req.boost, result.message, result.quiet)
                val offer = if (repeats.exhausted(rec.id, engine, language, req.boost)) {
                    transcriptionService.otherEngine(engine)?.takeUnless { repeats.exhausted(rec.id, it, language, req.boost) }
                } else null
                if (offer != null) Funnel.transcriptionEngineOffer(offer.name.lowercase(), tapped = false)
                _outcomes.emit(Outcome.Failed(rec.id, result.message, result.quiet, offer))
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

/**
 * Counts failures where the engine ran over the audio and found nothing usable (no audio, no speech, very quiet), per
 * recording, engine, language and boost. Those repeat deterministically, so after [LIMIT] of them the same run is not
 * offered again. Download, memory and other transient failures are not counted. Counts reset when the app is updated
 * (a new version may decode or recognise the file), when the language changes (it is part of the key) and on success.
 */
class RepeatGuard(private val store: PendingTranscription.Store, private val version: String = com.kreativekoala.echonote.BuildConfig.VERSION_NAME) {
    private fun load(): MutableMap<String, Int> {
        if (store.get(KEY_VERSION) != version) {
            store.put(KEY_COUNTS, null); store.put(KEY_MESSAGES, null); store.put(KEY_QUIET, null); store.put(KEY_VERSION, version)
        }
        return store.get(KEY_COUNTS).orEmpty().split('\n').mapNotNull { line ->
            val i = line.lastIndexOf('=')
            if (i <= 0) null else line.substring(0, i) to (line.substring(i + 1).toIntOrNull() ?: return@mapNotNull null)
        }.toMap(LinkedHashMap())
    }

    private fun save(map: Map<String, Int>) =
        store.put(KEY_COUNTS, map.entries.toList().takeLast(MAX_ENTRIES).joinToString("\n") { "${it.key}=${it.value}" })

    private fun key(id: String, engine: TranscriptionEngine, language: String, boost: Boolean) = "$id|${engine.name}|$language|$boost"

    @Synchronized
    fun count(id: String, engine: TranscriptionEngine, language: String, boost: Boolean): Int = load()[key(id, engine, language, boost)] ?: 0

    fun exhausted(id: String, engine: TranscriptionEngine, language: String, boost: Boolean): Boolean = count(id, engine, language, boost) >= LIMIT

    @Synchronized
    fun recordFailure(id: String, engine: TranscriptionEngine, language: String, boost: Boolean, message: String, quiet: Boolean = false) {
        val map = load()
        val k = key(id, engine, language, boost)
        val n = (map.remove(k) ?: 0) + 1
        map[k] = n
        save(map)
        val messages = messages().apply { remove(id); put(id, message.replace('\n', ' ').replace('\t', ' ')) }
        store.put(KEY_MESSAGES, messages.entries.toList().takeLast(MAX_ENTRIES).joinToString("\n") { "${it.key}\t${it.value}" })
        val q = quietIds().apply { remove(id); if (quiet) add(id) }
        store.put(KEY_QUIET, q.toList().takeLast(MAX_ENTRIES).joinToString("\n"))
    }

    /** Whether the last counted failure of [id] was the "very quiet" kind (the player then offers boost). */
    @Synchronized
    fun lastQuiet(id: String): Boolean = id in quietIds()

    private fun quietIds(): LinkedHashSet<String> {
        load()
        return store.get(KEY_QUIET).orEmpty().split('\n').filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
    }

    @Synchronized
    fun lastMessage(id: String): String? = messages()[id]

    @Synchronized
    fun clear(id: String) {
        val map = load()
        if (map.keys.removeAll { it.startsWith("$id|") }) save(map)
        val messages = messages()
        if (messages.remove(id) != null) {
            store.put(KEY_MESSAGES, messages.entries.joinToString("\n") { "${it.key}\t${it.value}" })
        }
        val q = quietIds()
        if (q.remove(id)) store.put(KEY_QUIET, q.joinToString("\n"))
    }

    private fun messages(): LinkedHashMap<String, String> {
        load()
        return store.get(KEY_MESSAGES).orEmpty().split('\n').mapNotNull { line ->
            val i = line.indexOf('\t')
            if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
        }.toMap(LinkedHashMap())
    }

    companion object {
        const val LIMIT = 2
        private const val MAX_ENTRIES = 60
        private const val KEY_COUNTS = "repeat_counts"
        private const val KEY_MESSAGES = "repeat_messages"
        private const val KEY_VERSION = "repeat_version"
        private const val KEY_QUIET = "repeat_quiet"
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
