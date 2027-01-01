package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.R
import android.content.Context
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import com.kreativekoala.echonote.data.model.TranscriptionEngine
import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.data.model.TranscriptionOutput
import com.kreativekoala.echonote.data.model.TranscriptSegment
import com.kreativekoala.echonote.data.repository.SettingsRepository
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import com.kreativekoala.echonote.diagnostics.TranscriptionFailure
import com.kreativekoala.echonote.modeldl.DownloadEnvironment
import com.kreativekoala.echonote.modeldl.DownloadFile
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import com.kreativekoala.echonote.measurement.FunnelLabels
import com.kreativekoala.echonote.measurement.ModelDownloadInfo
import com.kreativekoala.echonote.service.audio.AudioPcmDecoder
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import org.json.JSONObject

sealed class TranscriptionResult {
    /** [engine] is the engine that produced the text; it only feeds the closed `engine` label of the language funnel. */
    data class Success(val text: String, val segments: List<TranscriptSegment> = emptyList(), val engine: AsrEngine = AsrEngine.VOSK) : TranscriptionResult()
    /**
     * [quiet]: no words came back from a very quiet recording; the screen offers "Try again with boost".
     * [code]: fixed analytics code (one of FunnelTracker.ERROR_CODES); [content] is true when the engine ran over the audio
     * and found nothing usable, so running the same engine on the same file again would fail the same way.
     */
    data class Error(val message: String, val quiet: Boolean = false, val code: String = "exception", val content: Boolean = false) : TranscriptionResult()
}

class TranscriptionService @Inject constructor(
    private val context: Context,
    private val audioPlayerService: AudioPlayerService,
    private val settingsRepository: SettingsRepository
) {
    internal companion object {
        /**
         * Empty 10 ms polls tolerated after the input end before giving up on a decoder that never signals its own end
         * (about 2 s), so a broken codec cannot hang transcription.
         */
        const val DECODER_DRAIN_TRIES = 200

        /** The speaker-label model ("Identify speakers"); same figure as status_downloading_speaker_model. */
        const val SPEAKER_MODEL_MB = 46

        /** `MediaCodecInfo.isSoftwareOnly` exists from Android 10. */
        @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.Q)
        fun canFindSoftwareDecoder(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= Build.VERSION_CODES.Q
    }

    /**
     * Model downloads are cancelled only by an explicit request ([cancelDownload]), never because the screen that started
     * them went away: the previous downloader ran to completion in that case and still does (the partial file is also kept
     * across process death, and the next transcription resumes it). Nothing in the UI calls [cancelDownload] yet.
     */
    @Volatile private var downloadCancelRequested = false

    fun cancelDownload() { downloadCancelRequested = true }

    internal fun newDownloadEnvironment(): DownloadEnvironment = DownloadEnvironment(isCancelled = { downloadCancelRequested }, isOnline = { ConnectivityProbe.isOnline(context) })

    private val _isTranscribing = MutableStateFlow(false)
    val isTranscribing: StateFlow<Boolean> = _isTranscribing

    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript

    /** Replaced in unit tests: the real constructor needs Vosk's native library. */
    internal var newRecognizer: (Model) -> Recognizer = { Recognizer(it, 16000.0f) }

    // Cache models per language
    private val modelCache = mutableMapOf<TranscriptionLanguage, Model>()

    private fun modelDir(language: TranscriptionLanguage): File =
        File(context.filesDir, language.modelDirName)

    /** Closed labels for a model download (language funnel); only built while that flag is on. */
    private fun downloadInfo(language: TranscriptionLanguage, engine: String, fetchBytes: Long) = ModelDownloadInfo(
        language = FunnelLabels.transcriptionLanguage(language),
        engine = engine,
        size = FunnelLabels.sizeBucket(fetchBytes),
        free = FunnelLabels.freeSpaceBucket(context.filesDir.usableSpace)
    )

    fun isAvailable(): Boolean = true

    /** The quality a run really uses with [override] (or the Settings value), after the language and memory rules. */
    suspend fun effectiveEngine(override: TranscriptionEngine? = null): TranscriptionEngine {
        val language = settingsRepository.transcriptionLanguage.first()
        val accurate = (override ?: settingsRepository.transcriptionEngine.first()) == TranscriptionEngine.ACCURATE
        if (!accurate && EnginePlan.fastIsUsable(language)) return TranscriptionEngine.FAST
        return when (val plan = EnginePlan.resolve(language, DeviceMemory.totalBytes(context))) {
            is Resolution.Run -> if (plan.engine != AsrEngine.VOSK) TranscriptionEngine.ACCURATE else TranscriptionEngine.FAST
            is Resolution.NeedsBiggerPhone -> if (EnginePlan.fastIsUsable(language)) TranscriptionEngine.FAST else TranscriptionEngine.ACCURATE
        }
    }

    /** The other quality, when it runs a different engine for the current language on this phone; null when there is none. */
    suspend fun otherEngine(current: TranscriptionEngine): TranscriptionEngine? {
        val language = settingsRepository.transcriptionLanguage.first()
        return when (current) {
            TranscriptionEngine.ACCURATE -> if (language.hasVosk && EnginePlan.fastIsUsable(language)) TranscriptionEngine.FAST else null
            TranscriptionEngine.FAST -> when (val plan = EnginePlan.resolve(language, DeviceMemory.totalBytes(context))) {
                is Resolution.Run -> if (plan.engine != AsrEngine.VOSK) TranscriptionEngine.ACCURATE else null
                is Resolution.NeedsBiggerPhone -> null
            }
        }
    }

    /** Identifies the language setting, so failure counts reset when the person changes it. */
    suspend fun languageKey(): String = settingsRepository.transcriptionLanguage.first().name

    /**
     * About how many MB the next [transcribe] would download first (0 when its model is already on the phone). Follows the
     * same engine choice as [transcribe]; Int.MAX_VALUE when it cannot tell, so a caller deciding about mobile data waits.
     */
    suspend fun pendingDownloadMb(): Int = withContext(Dispatchers.IO) {
        try {
            val language = settingsRepository.transcriptionLanguage.first()
            val accurateSetting = settingsRepository.transcriptionEngine.first() == TranscriptionEngine.ACCURATE
            if (accurateSetting || !EnginePlan.fastIsUsable(language)) {
                when (val plan = EnginePlan.resolve(language, DeviceMemory.totalBytes(context))) {
                    is Resolution.Run -> if (plan.engine != AsrEngine.VOSK) {
                        val layout = SherpaModels.forEngine(plan.engine) ?: return@withContext 0
                        var mb = if (ModelDownloader.isReady(File(context.filesDir, layout.dirName), layout.files)) 0 else plan.engine.downloadMb
                        if (settingsRepository.identifySpeakers.first() &&
                            !ModelDownloader.isReady(File(context.filesDir, SherpaModels.DIARIZATION_DIR), SherpaModels.DIARIZATION)
                        ) mb += SPEAKER_MODEL_MB
                        return@withContext mb
                    }
                    is Resolution.NeedsBiggerPhone -> if (!EnginePlan.fastIsUsable(language)) return@withContext 0 // nothing is downloaded
                }
            }
            val pack = language.vosk ?: return@withContext 0
            val dir = modelDir(language)
            if (dir.exists() && dir.listFiles()?.isNotEmpty() == true) 0 else pack.sizeMb
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Int.MAX_VALUE
        }
    }

    /**
     * [boost]: "Try again with boost" after a very quiet result: no silence gate and a higher gain cap.
     * [engine]: run this quality instead of the one in Settings, for this run only (the error card's offer of the other
     * engine after repeated failures); Settings are not changed.
     */
    suspend fun transcribe(fileUri: String, boost: Boolean = false, engine: TranscriptionEngine? = null): TranscriptionResult = withContext(Dispatchers.IO) {
        val file = File(fileUri)
        if (!file.exists()) {
            FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, reason = ReportReason.FILE_MISSING)
            return@withContext TranscriptionResult.Error(context.getString(R.string.err_file_not_found), code = "file_missing")
        }

        downloadCancelRequested = false
        _isTranscribing.value = true
        val startedAtMs = android.os.SystemClock.elapsedRealtime()
        _progress.value = 0f
        _statusMessage.value = null
        _partialTranscript.value = ""

        // Release ExoPlayer before opening MediaCodec — ExoPlayer must be released on main thread
        withContext(Dispatchers.Main) {
            audioPlayerService.release()
        }

        var engineInUse = AsrEngine.VOSK // for the failure report
        try {
            val language = settingsRepository.transcriptionLanguage.first()

            // Accurate picks the best engine for the language that fits this phone; where that is Vosk it is the same as
            // Fast. Languages whose Fast (Vosk) model is missing or too poor (see EnginePlan.fastIsUsable) always take their
            // Accurate engine. On a phone with too little RAM for an engine the next one down runs, and when none fits the
            // user is told the language needs a bigger phone (see EnginePlan.resolve).
            val accurateSetting = (engine ?: settingsRepository.transcriptionEngine.first()) == TranscriptionEngine.ACCURATE
            if (accurateSetting || !EnginePlan.fastIsUsable(language)) {
                when (val plan = EnginePlan.resolve(language, DeviceMemory.totalBytes(context))) {
                    is Resolution.Run -> if (plan.engine != AsrEngine.VOSK) {
                        engineInUse = plan.engine
                        return@withContext transcribeWithSherpa(fileUri, language, plan.engine, boost)
                    }
                    is Resolution.NeedsBiggerPhone -> if (!EnginePlan.fastIsUsable(language)) {
                        return@withContext TranscriptionResult.Error(
                            context.getString(R.string.err_needs_bigger_phone, language.displayName, plan.best.engine.displayName, plan.best.engine.downloadMb),
                            code = "needs_bigger_phone"
                        )
                    }
                }
            }

            // Ensure model is ready
            val model = getOrDownloadModel(language)
                ?: return@withContext TranscriptionResult.Error(
                    context.getString(R.string.err_model_load), code = "model_load"
                )

            _statusMessage.value = context.getString(R.string.status_transcribing)
            _progress.value = 0.3f

            // "Try again with boost" on the Fast engine: measure the whole recording first, then lift it to speech level.
            val gain = if (boost) {
                val level = measureLevel(fileUri)
                QuietAudio.gain(level.loudestP95, QuietAudio.BOOST_MAX_GAIN)
            } else 1f

            // Decode and transcribe in one streaming pass — no full PCM buffer in memory
            var decodeError: Throwable? = null
            val meter = LevelMeter()
            val atRecordedLevel = decodeAndRecognize(fileUri, model, onError = { decodeError = it }, gain = gain, meter = meter) { partial ->
                _partialTranscript.value = partial
            }
            meter.finish()
            val decodedSamples = meter.samples

            // Quiet speech (a phone in a pocket, a speaker across the room): Vosk hears nothing at the recorded level. The
            // Accurate engines bring every window up to speech level by themselves; do the same here once before giving up,
            // instead of reporting an empty result and leaving it to "Try again with boost". Silence (below the gate) is not retried.
            val retryGain = QuietAudio.gain(meter.loudestP95)
            val output = if ((atRecordedLevel == null || atRecordedLevel.text.isBlank()) && !boost && decodedSamples > 0 &&
                meter.loudestDbfs < QuietAudio.QUIET_RECORDING_DBFS && meter.loudestDbfs >= QuietAudio.SILENCE_DBFS && retryGain > 1f
            ) {
                android.util.Log.i("TranscriptionService", "no words at recorded level; retrying with gain $retryGain")
                decodeAndRecognize(fileUri, model, onError = {}, gain = retryGain) { partial -> _partialTranscript.value = partial } ?: atRecordedLevel
            } else atRecordedLevel

            _progress.value = 1f

            if (output == null || output.text.isBlank()) {
                val quiet = decodedSamples > 0 && meter.loudestDbfs < QuietAudio.QUIET_RECORDING_DBFS
                reportNoText(AsrEngine.VOSK, decodeError, decodedSamples, mapOf("quiet" to quiet.toString(), "boost" to boost.toString()))
                when {
                    decodedSamples == 0L -> TranscriptionResult.Error(context.getString(R.string.err_no_audio), code = "no_audio", content = true)
                    // Silent or very quiet: say so and offer "Try again with boost" (no boost left to offer after a boosted run).
                    quiet && !boost -> TranscriptionResult.Error(context.getString(R.string.transcription_quiet_body), quiet = true, code = "quiet", content = true)
                    else -> TranscriptionResult.Error(context.getString(R.string.err_no_speech), code = "no_speech", content = true)
                }
            } else {
                TranscriptionResult.Success(output.text, output.segments)
            }
        } catch (e: CancellationException) {
            throw e // the user (or the screen going away) cancelled: control flow, not a failure; nothing is reported or asked
        } catch (e: Exception) {
            FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, e, ReportReason.EXCEPTION, mapOf("engine" to engineInUse.name))
            // Never e.message: it is developer text ("Unable to resolve host ...", "MediaCodec ... 0x80001001"), English only, and
            // can carry a path. The failure report above has the details.
            TranscriptionResult.Error(context.getString(R.string.err_transcription_failed, context.getString(R.string.err_unknown)), code = "exception")
        } finally {
            android.util.Log.i("TranscriptionService", "transcribe finished in ${android.os.SystemClock.elapsedRealtime() - startedAtMs} ms")
            _isTranscribing.value = false
            _progress.value = 0f
            _statusMessage.value = null
            _partialTranscript.value = ""
        }
    }

    private suspend fun getOrDownloadModel(language: TranscriptionLanguage): Model? {
        if (!language.hasVosk) return null // no Fast model for this language
        // Return cached model if available
        modelCache[language]?.let { return it }

        val dir = modelDir(language)
        // Check if model is already on disk
        if (dir.exists() && dir.listFiles()?.isNotEmpty() == true) {
            return try {
                _statusMessage.value = context.getString(R.string.status_loading_model)
                val model = Model(dir.absolutePath)
                modelCache[language] = model
                model
            } catch (e: Exception) {
                // Model files corrupted, re-download
                FailureReporter.failure(ReportFlow.MODEL_LOAD, e, ReportReason.CACHED_MODEL_UNREADABLE, mapOf("model" to language.modelDirName))
                dir.deleteRecursively()
                downloadAndExtractModel(language)
            }
        }

        return downloadAndExtractModel(language)
    }

    private suspend fun downloadAndExtractModel(language: TranscriptionLanguage): Model? = withContext(Dispatchers.IO) {
        _statusMessage.value = context.getString(R.string.status_downloading_language_model, language.displayName)
        _progress.value = 0.05f

        val pack = language.vosk ?: return@withContext null
        val tempZip = FastModelPrefetcher.voskZipFile(context, language) // shared with the background prefetch, so a .part resumes
        val dir = modelDir(language)
        var stage = "download" // for the failure report

        try {
            // Resumable, retried, free-space-checked and hash-verified download; the zip is unpacked into a staging
            // folder and moved into place only when complete, so the model folder is never half there.
            Funnel.trackModelDownload({ downloadInfo(language, AsrEngine.VOSK.name.lowercase(), pack.sizeBytes) }) {
                ModelDownloader.ensureZip(
                    dir, tempZip, DownloadFile(listOf(pack.url), pack.zipName, pack.sizeBytes, pack.sha256),
                    newDownloadEnvironment()
                ) { fraction ->
                    _progress.value = 0.05f + fraction * 0.23f
                    if (fraction < 0.8f) {
                        _statusMessage.value = context.getString(R.string.status_downloading_model_pct, (fraction / 0.8f * 100).toInt())
                    } else if (stage == "download") {
                        stage = "extract"
                        _statusMessage.value = context.getString(R.string.status_extracting_model)
                    }
                }
            }

            // Load model
            _statusMessage.value = context.getString(R.string.status_loading_model)
            _progress.value = 0.28f
            stage = "load"
            val model = Model(dir.absolutePath)
            modelCache[language] = model
            model
        } catch (e: CancellationException) {
            throw e // the user cancelled the download; the partial file is kept and continues next time
        } catch (e: ModelDownloadException) {
            ModelDownloader.reportFailure(e, language.modelDirName, null)
            null
        } catch (e: Exception) {
            FailureReporter.failure(
                if (stage == "load") ReportFlow.MODEL_LOAD else ReportFlow.MODEL_DOWNLOAD, e, ReportReason.EXCEPTION,
                mapOf("model" to language.modelDirName, "stage" to stage)
            )
            if (stage == "load") dir.deleteRecursively()
            null
        }
    }

    /**
     * Accurate path: download the language's model once, decode the recording into 16 kHz mono chunks,
     * and optionally label speakers afterwards. Memory is held to one 28 s window plus, when speakers are
     * requested, the audio itself (recordings up to 30 minutes).
     */
    private suspend fun transcribeWithSherpa(fileUri: String, language: TranscriptionLanguage, engine: AsrEngine, boost: Boolean = false): TranscriptionResult {
        val layout = SherpaModels.forEngine(engine) ?: return TranscriptionResult.Error("Fast engine selected", code = "engine_unavailable")
        val dirName = layout.dirName
        val files = layout.files
        val modelDir = File(context.filesDir, dirName)
        val wantSpeakers = settingsRepository.identifySpeakers.first()
        val diarizationDir = File(context.filesDir, SherpaModels.DIARIZATION_DIR)
        // The Whisper base model of earlier builds is no longer used; free its ~160 MB.
        File(context.filesDir, SherpaModels.LEGACY_WHISPER_BASE_DIR).takeIf { it.exists() }?.deleteRecursively()

        var fetching = dirName // which model a download failure is about
        val env = newDownloadEnvironment()
        // Before a large first download, check that the recording has audio at all and is not silent: a silent or undecodable
        // file would otherwise cost a 60-490 MB download and then fail anyway.
        if (!ModelDownloader.isReady(modelDir, files)) {
            val level = measureLevel(fileUri)
            if (level.samples == 0L) {
                reportNoText(engine, lastDecodeError, 0L, mapOf("stage" to "precheck"))
                return TranscriptionResult.Error(context.getString(R.string.err_no_audio), code = "no_audio", content = true)
            }
            if (!boost && level.loudestDbfs < QuietAudio.SILENCE_DBFS) {
                reportNoText(engine, null, level.samples, mapOf("stage" to "precheck", "quiet" to "true"))
                return TranscriptionResult.Error(context.getString(R.string.transcription_quiet_body), quiet = true, code = "quiet", content = true)
            }
        }

        try {
            if (!ModelDownloader.isReady(modelDir, files)) {
                _statusMessage.value = context.getString(R.string.status_downloading_engine_model, language.displayName, engine.downloadMb)
                val fetchBytes = layout.archive?.sizeBytes ?: files.sumOf { it.sizeBytes }
                Funnel.trackModelDownload({ downloadInfo(language, engine.name.lowercase(), fetchBytes) }) {
                    if (layout.archive != null) {
                        ModelDownloader.ensureArchive(modelDir, layout.archive, env) { _progress.value = 0.02f + it * 0.2f }
                    } else {
                        ModelDownloader.ensure(modelDir, files, env) { _progress.value = 0.02f + it * 0.2f }
                    }
                }
            } else {
                // Installed before end-to-end hashing: check it once in the background and record the result (never deletes).
                ModelIntegrityAudit.scheduleOnce(File(context.filesDir, "model-integrity.properties"), modelDir, dirName, files)
            }
            if (wantSpeakers && !ModelDownloader.isReady(diarizationDir, SherpaModels.DIARIZATION)) {
                _statusMessage.value = context.getString(R.string.status_downloading_speaker_model, SPEAKER_MODEL_MB)
                fetching = SherpaModels.DIARIZATION_DIR
                ModelDownloader.ensure(diarizationDir, SherpaModels.DIARIZATION, env) { _progress.value = 0.22f + it * 0.03f }
            }
        } catch (e: CancellationException) {
            throw e // the user cancelled the download; the partial file is kept and continues next time
        } catch (e: Exception) {
            ModelDownloader.reportFailure(e, fetching, engine)
            return TranscriptionResult.Error(context.getString(R.string.err_accurate_download), code = "model_download")
        }

        _statusMessage.value = context.getString(R.string.status_transcribing)
        _progress.value = 0.25f
        val languageCode = EnginePlan.languageCode(language)

        var finalWords: List<TranscriptSegment>? = null
        var keptAudio: Pair<ShortArray, Int>? = null
        // Pass 1 skips silent windows; when it gives no words at all (a very quiet phone, every window skipped or empty), pass 2
        // runs once more with the gate off on normalised audio. "Try again with boost" goes straight to that pass, with a higher cap.
        val gatePasses = if (boost) listOf(false) else listOf(true, false)
        val maxGain = if (boost) QuietAudio.BOOST_MAX_GAIN else QuietAudio.MAX_GAIN
        var loudestDbfs = -120.0
        var noWordsReport: Map<String, String> = emptyMap()
        var lastDecodedSamples = 0L
        try {
            passes@ for ((passIndex, gateOn) in gatePasses.withIndex()) {
                val transcriber = SherpaTranscriber(engine, modelDir, languageCode, keepAudio = wantSpeakers, gate = gateOn, maxGain = maxGain) {
                    _partialTranscript.value = it
                }
                try {
                var decodeError: Throwable? = null
                var decodedSamples = 0L // for the failure report
                val hasAudio = decodeAudio(
                    fileUri,
                    onProgress = { _progress.value = 0.25f + it * 0.6f },
                    onError = { decodeError = it }
                ) { samples, count ->
                    decodedSamples += count
                    transcriber.accept(samples, count)
                }
                if (!hasAudio) {
                    reportNoText(engine, decodeError, decodedSamples)
                    return TranscriptionResult.Error(context.getString(R.string.err_no_audio), code = "no_audio", content = true)
                }
                transcriber.finish()

                loudestDbfs = maxOf(loudestDbfs, transcriber.loudestP95Dbfs)
                var words = transcriber.words.toList()
                if (words.isEmpty()) {
                    noWordsReport = noWordsDetail(transcriber, language) + ("pass" to (passIndex + 1).toString())
                    lastDecodedSamples = decodedSamples
                    android.util.Log.i("TranscriptionService", "no words (pass ${passIndex + 1}, gate=$gateOn, loudest ${loudestDbfs.toInt()} dBFS)")
                    continue@passes
                }

                if (wantSpeakers) {
                    val kept = transcriber.keptAudio()
                    if (kept == null) {
                        _statusMessage.value = context.getString(R.string.status_speakers_skipped)
                    } else {
                        _statusMessage.value = context.getString(R.string.status_identifying_speakers)
                        try {
                            val spans = SpeakerDiarizer(diarizationDir).diarize(kept.first, kept.second) {
                                _progress.value = 0.85f + it * 0.13f
                            }
                            words = smoothSpeakersBySentence(assignSpeakers(words, spans))
                        } catch (e: Exception) {
                            android.util.Log.e("TranscriptionService", "diarization failed", e)
                            FailureReporter.failure(ReportFlow.TRANSCRIPTION_SPEAKERS, e, ReportReason.EXCEPTION, mapOf("engine" to engine.name))
                        }
                    }
                }
                finalWords = words
                keptAudio = transcriber.keptAudio()
                break@passes
                } finally {
                    transcriber.close()
                }
            }
        } catch (e: OutOfMemoryError) {
            FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, e, ReportReason.OUT_OF_MEMORY, mapOf("engine" to engine.name))
            return TranscriptionResult.Error(context.getString(R.string.err_out_of_memory), code = "low_memory")
        }

        // The main model is closed now, so its memory is free for the Vosk pass.
        var words = finalWords ?: return noWordsResult(fileUri, language, engine, loudestDbfs, lastDecodedSamples, noWordsReport)
        if (settingsRepository.markUncertainWords.first() && UncertainWords.supports(language, engine)) {
            words = markUncertainWords(fileUri, language, words, keptAudio)
        }
        _progress.value = 1f
        return TranscriptionResult.Success(joinWords(words.map { it.word }), words, engine)
    }

    /**
     * Second opinion for "Mark uncertain words": runs Vosk over the same recording and marks the words it does
     * not agree with. Never throws and never fails the transcription; on any problem (model cannot be fetched,
     * out of memory, bad audio) the words come back unmarked and the reason goes to the log only.
     * Uses the audio kept for speaker labels when there is one, otherwise decodes the file a second time.
     */
    private suspend fun markUncertainWords(
        fileUri: String,
        language: TranscriptionLanguage,
        words: List<TranscriptSegment>,
        kept: Pair<ShortArray, Int>?
    ): List<TranscriptSegment> {
        val startedAtMs = android.os.SystemClock.elapsedRealtime()
        return try {
            _statusMessage.value = context.getString(R.string.status_checking_uncertain)
            _progress.value = 0.85f
            val model = getOrDownloadModel(language)
            if (model == null) {
                android.util.Log.w("TranscriptionService", "uncertain words skipped: Vosk model unavailable")
                return words
            }
            _statusMessage.value = context.getString(R.string.status_checking_uncertain)
            val second = recognizeVoskWords(fileUri, model, kept) { _progress.value = 0.88f + it * 0.1f }
            if (second == null) {
                android.util.Log.w("TranscriptionService", "uncertain words skipped: Vosk pass produced nothing")
                return words
            }
            val marked = UncertainWords.mark(words, second, UncertainWords.comparesCharacters(language))
            android.util.Log.i(
                "TranscriptionService",
                "uncertain words: ${marked.count { it.uncertain }} of ${marked.size} marked in " +
                    "${android.os.SystemClock.elapsedRealtime() - startedAtMs} ms (${if (kept != null) "reused audio" else "decoded twice"})"
            )
            marked
        } catch (e: Exception) {
            android.util.Log.w("TranscriptionService", "uncertain words skipped", e)
            FailureReporter.failure(ReportFlow.TRANSCRIPTION_UNCERTAIN_WORDS, e, ReportReason.EXCEPTION)
            words
        } catch (e: OutOfMemoryError) {
            android.util.Log.w("TranscriptionService", "uncertain words skipped: out of memory")
            FailureReporter.failure(ReportFlow.TRANSCRIPTION_UNCERTAIN_WORDS, e, ReportReason.OUT_OF_MEMORY)
            words
        }
    }

    /** Every word Vosk heard in the recording (all sentences, not only the last), or null when it heard none. */
    private fun recognizeVoskWords(
        fileUri: String,
        model: Model,
        kept: Pair<ShortArray, Int>?,
        onProgress: (Float) -> Unit
    ): List<String>? {
        val recognizer = Recognizer(model, 16000.0f)
        recognizer.setWords(true)
        try {
            val out = ArrayList<String>()
            fun collect(json: String) {
                val arr = JSONObject(json).optJSONArray("result") ?: return
                for (i in 0 until arr.length()) arr.getJSONObject(i).optString("word").takeIf { it.isNotBlank() }?.let { out.add(it) }
            }
            val chunk = ByteArray(8192)
            var pos = 0
            fun feed() {
                if (recognizer.acceptWaveForm(chunk, pos)) collect(recognizer.result)
                pos = 0
            }
            fun accept(samples: ShortArray, count: Int) {
                for (i in 0 until count) {
                    val v = samples[i].toInt()
                    chunk[pos++] = (v and 0xFF).toByte()
                    chunk[pos++] = ((v shr 8) and 0xFF).toByte()
                    if (pos >= chunk.size) feed()
                }
            }
            if (kept != null) {
                accept(kept.first, kept.second)
            } else if (!decodeAudio(fileUri, onProgress = onProgress) { samples, count -> accept(samples, count) }) {
                return null
            }
            if (pos > 0) feed()
            collect(recognizer.finalResult)
            return out.takeIf { it.isNotEmpty() }
        } finally {
            recognizer.close()
        }
    }

    /**
     * [decodedSamples] is how much 16 kHz audio the decoder produced. It, not the missing text, decides between "no audio"
     * and "audio without words"; only its rough length range is sent.
     */
    private fun reportNoText(engine: AsrEngine, decodeError: Throwable?, decodedSamples: Long, extra: Map<String, String> = emptyMap()) {
        val hadAudio = decodedSamples > 0
        val decode = lastDecodeInfo
        FailureReporter.failure(
            ReportFlow.TRANSCRIPTION_RUN, decodeError, TranscriptionFailure.noTextReason(if (hadAudio) null else decodeError, hadAudio),
            mapOf("engine" to engine.name) +
                (if (hadAudio) mapOf("duration" to FunnelTracker.durationBucket(decodedSamples / 16)) else emptyMap()) +
                (if (decode != null) decodeLabels(decode) else emptyMap()) +
                extra
        )
    }

    /** Closed labels of the last decode (what the file is, which decoder ran, where it failed) for failure reports. */
    private fun decodeLabels(info: AudioPcmDecoder.Info): Map<String, String> =
        mapOf("container" to info.container, "codec" to info.codec, "decoder" to info.decoder) +
            (if (info.stage.isNotEmpty()) mapOf("decode_stage" to info.stage) else emptyMap())

    /** Decodes the whole recording once without recognising it: how much audio there is and how loud its loudest second is. */
    private fun measureLevel(fileUri: String): LevelMeter {
        val meter = LevelMeter()
        lastDecodeError = null
        decodeAudio(fileUri, onError = { lastDecodeError = it }) { samples, count -> meter.accept(samples, count) }
        meter.finish()
        return meter
    }

    /**
     * Every accurate pass gave no words. Where the language's Fast (Vosk) model is usable, try it once (it has no level gate);
     * otherwise, or when it hears nothing either, report it, and tell a very quiet recording apart from one with no speech.
     */
    private suspend fun noWordsResult(
        fileUri: String,
        language: TranscriptionLanguage,
        engine: AsrEngine,
        loudestDbfs: Double,
        decodedSamples: Long,
        report: Map<String, String>
    ): TranscriptionResult {
        if (EnginePlan.fastIsUsable(language)) {
            try {
                getOrDownloadModel(language)?.let { model ->
                    _statusMessage.value = context.getString(R.string.status_transcribing)
                    val output = decodeAndRecognize(fileUri, model, onError = {}, onDecoded = {}) { _partialTranscript.value = it }
                    if (output != null && output.text.isNotBlank()) {
                        _progress.value = 1f
                        return TranscriptionResult.Success(output.text, output.segments, AsrEngine.VOSK)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("TranscriptionService", "Vosk fallback after no words failed", e)
            }
        }
        reportNoText(engine, decodeError = null, decodedSamples, report + ("quiet" to (loudestDbfs < QuietAudio.QUIET_RECORDING_DBFS).toString()))
        return if (loudestDbfs < QuietAudio.QUIET_RECORDING_DBFS) {
            TranscriptionResult.Error(context.getString(R.string.transcription_quiet_body), quiet = true, code = "quiet", content = true)
        } else {
            TranscriptionResult.Error(context.getString(R.string.err_no_speech), code = "no_speech", content = true)
        }
    }

    /** Closed labels telling quiet audio apart from a language or model problem when Whisper/Sherpa returns no words. */
    private fun noWordsDetail(t: SherpaTranscriber, language: TranscriptionLanguage): Map<String, String> = mapOf(
        "language" to FunnelLabels.transcriptionLanguage(language),
        "silent_windows" to t.silentWindows.coerceAtMost(99).toString(),
        "empty_windows" to t.emptyWindows.coerceAtMost(99).toString(),
        "loudest_level" to when { // i18n-ok: report wire value
            t.loudestMeanAbs < 40 -> "lt40"
            t.loudestMeanAbs < 100 -> "40-100"
            t.loudestMeanAbs < 300 -> "100-300"
            t.loudestMeanAbs < 1000 -> "300-1000"
            else -> "ge1000"
        }
    )

    /** Labels of the most recent decode, for failure reports (one transcription runs at a time). */
    @Volatile private var lastDecodeInfo: AudioPcmDecoder.Info? = null
    @Volatile private var lastDecodeError: Throwable? = null

    /**
     * Decodes [fileUri] to 16 kHz mono PCM and hands it to [onChunk] as it is produced, so the whole recording is never held
     * in memory. Returns false when nothing could be decoded (no audio track, no decoder, or every decoder and fallback
     * failed), in which case [onError] is told why if an exception said so. See [AudioPcmDecoder] for the decoders tried.
     */
    private fun decodeAudio(
        fileUri: String,
        onProgress: (Float) -> Unit = {},
        onError: (Throwable) -> Unit = {},
        onChunk: (ShortArray, Int) -> Unit
    ): Boolean {
        var rate = -1
        var ratio = 1.0
        var srcOffset = 0.0
        val result = AudioPcmDecoder.decode(fileUri, onProgress) { mono, sampleRate ->
            if (sampleRate != rate) { rate = sampleRate; ratio = sampleRate.toDouble() / 16000.0; srcOffset = 0.0 }
            val (resampled, nextOffset) = resampleByAveraging(mono, ratio, srcOffset)
            srcOffset = nextOffset
            if (resampled.isNotEmpty()) onChunk(resampled, resampled.size)
        }
        lastDecodeInfo = result.info
        val info = result.info
        android.util.Log.i(
            "TranscriptionService",
            "decode: container=${info.container} codec=${info.codec} decoder=${info.decoder} stage=${info.stage} samples=${result.samples}"
        )
        if (!result.ok) info.error?.let(onError)
        return result.ok
    }

    /** Vosk path: stream the decoded audio into a Vosk recognizer and keep every sentence it finishes. */
    private fun decodeAndRecognize(
        fileUri: String,
        model: Model,
        onError: (Throwable) -> Unit,
        onDecoded: (Int) -> Unit = {},
        gain: Float = 1f,
        meter: LevelMeter? = null,
        onPartial: (String) -> Unit = {}
    ): TranscriptionOutput? {
        val recognizer = newRecognizer(model)
        recognizer.setWords(true)
        try {
            val voskChunk = ByteArray(8192)
            var voskChunkPos = 0
            // One result per finished sentence, plus the last one. Reading `result` consumes a sentence, so
            // each must be kept here; the final result alone holds only the text after the last pause.
            val results = mutableListOf<String>()

            fun feed() {
                if (recognizer.acceptWaveForm(voskChunk, voskChunkPos)) {
                    val raw = recognizer.result
                    results += raw
                    val sentence = JSONObject(raw).optString("text", "")
                    if (sentence.isNotBlank()) onPartial(sentence)
                }
                voskChunkPos = 0
            }

            val hasAudio = decodeAudio(
                fileUri,
                onProgress = { _progress.value = 0.3f + it * 0.65f },
                onError = onError
            ) { samples, count ->
                onDecoded(count)
                meter?.accept(samples, count) // level before any boost: it decides "very quiet"
                QuietAudio.amplify(samples, count, gain)
                for (i in 0 until count) {
                    val s = samples[i].toInt()
                    voskChunk[voskChunkPos++] = (s and 0xFF).toByte()
                    voskChunk[voskChunkPos++] = ((s shr 8) and 0xFF).toByte()
                    if (voskChunkPos >= voskChunk.size) feed()
                }
            }
            if (!hasAudio) return null
            if (voskChunkPos > 0) feed()

            results += recognizer.finalResult
            return mergeVoskResults(results)
        } catch (e: Exception) {
            android.util.Log.e("TranscriptionService", "decodeAndRecognize failed", e)
            onError(e)
            return null
        } finally {
            recognizer.close()
        }
    }
}
