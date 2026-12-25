package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.R
import android.content.Context
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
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
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import org.json.JSONObject

sealed class TranscriptionResult {
    /** [engine] is the engine that produced the text; it only feeds the closed `engine` label of the language funnel. */
    data class Success(val text: String, val segments: List<TranscriptSegment> = emptyList(), val engine: AsrEngine = AsrEngine.VOSK) : TranscriptionResult()
    /** [quiet]: no words came back from a very quiet recording; the screen offers "Try again with boost". */
    data class Error(val message: String, val quiet: Boolean = false) : TranscriptionResult()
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

    /** [boost]: "Try again with boost" after a very quiet result: no silence gate and a higher gain cap. */
    suspend fun transcribe(fileUri: String, boost: Boolean = false): TranscriptionResult = withContext(Dispatchers.IO) {
        val file = File(fileUri)
        if (!file.exists()) {
            FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, reason = ReportReason.FILE_MISSING)
            return@withContext TranscriptionResult.Error(context.getString(R.string.err_file_not_found))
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
            val accurateSetting = settingsRepository.transcriptionEngine.first() == TranscriptionEngine.ACCURATE
            if (accurateSetting || !EnginePlan.fastIsUsable(language)) {
                when (val plan = EnginePlan.resolve(language, DeviceMemory.totalBytes(context))) {
                    is Resolution.Run -> if (plan.engine != AsrEngine.VOSK) {
                        engineInUse = plan.engine
                        return@withContext transcribeWithSherpa(fileUri, language, plan.engine, boost)
                    }
                    is Resolution.NeedsBiggerPhone -> if (!EnginePlan.fastIsUsable(language)) {
                        return@withContext TranscriptionResult.Error(
                            context.getString(R.string.err_needs_bigger_phone, language.displayName, plan.best.engine.displayName, plan.best.engine.downloadMb)
                        )
                    }
                }
            }

            // Ensure model is ready
            val model = getOrDownloadModel(language)
                ?: return@withContext TranscriptionResult.Error(
                    context.getString(R.string.err_model_load)
                )

            _statusMessage.value = context.getString(R.string.status_transcribing)
            _progress.value = 0.3f

            // Decode and transcribe in one streaming pass — no full PCM buffer in memory
            var decodeError: Throwable? = null
            var decodedSamples = 0L // for the failure report
            val output = decodeAndRecognize(fileUri, model, onError = { decodeError = it }, onDecoded = { decodedSamples += it }) { partial ->
                _partialTranscript.value = partial
            }

            _progress.value = 1f

            if (output == null || output.text.isBlank()) {
                reportNoText(AsrEngine.VOSK, decodeError, decodedSamples)
                TranscriptionResult.Error(context.getString(R.string.err_no_speech))
            } else {
                TranscriptionResult.Success(output.text, output.segments)
            }
        } catch (e: CancellationException) {
            throw e // the user (or the screen going away) cancelled: control flow, not a failure; nothing is reported or asked
        } catch (e: Exception) {
            FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, e, ReportReason.EXCEPTION, mapOf("engine" to engineInUse.name))
            TranscriptionResult.Error(context.getString(R.string.err_transcription_failed, e.message ?: context.getString(R.string.err_unknown)))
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
        val tempZip = File(context.cacheDir, "vosk-model-${language.name.lowercase()}.zip")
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
     * Find a software-only decoder for the given MIME type.
     * Software decoders don't share the hardware codec pool with ExoPlayer.
     * Null before Android 10, where codecs cannot be asked (calling `isSoftwareOnly` there crashes): the caller then
     * takes the system's default decoder.
     */
    private fun findSoftwareDecoder(mime: String): MediaCodec? {
        if (!canFindSoftwareDecoder()) return null
        val list = MediaCodecList(MediaCodecList.ALL_CODECS)
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            if (!info.isSoftwareOnly) continue
            if (info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) {
                return try { MediaCodec.createByCodecName(info.name) } catch (_: Exception) { null }
            }
        }
        return null
    }

    /**
     * Accurate path: download the language's model once, decode the recording into 16 kHz mono chunks,
     * and optionally label speakers afterwards. Memory is held to one 28 s window plus, when speakers are
     * requested, the audio itself (recordings up to 30 minutes).
     */
    private suspend fun transcribeWithSherpa(fileUri: String, language: TranscriptionLanguage, engine: AsrEngine, boost: Boolean = false): TranscriptionResult {
        val layout = SherpaModels.forEngine(engine) ?: return TranscriptionResult.Error("Fast engine selected")
        val dirName = layout.dirName
        val files = layout.files
        val modelDir = File(context.filesDir, dirName)
        val wantSpeakers = settingsRepository.identifySpeakers.first()
        val diarizationDir = File(context.filesDir, SherpaModels.DIARIZATION_DIR)
        // The Whisper base model of earlier builds is no longer used; free its ~160 MB.
        File(context.filesDir, SherpaModels.LEGACY_WHISPER_BASE_DIR).takeIf { it.exists() }?.deleteRecursively()

        var fetching = dirName // which model a download failure is about
        val env = newDownloadEnvironment()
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
            return TranscriptionResult.Error(context.getString(R.string.err_accurate_download, e.message ?: context.getString(R.string.err_unknown)))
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
                    return TranscriptionResult.Error(context.getString(R.string.err_no_audio))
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
            return TranscriptionResult.Error(context.getString(R.string.err_out_of_memory))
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
        FailureReporter.failure(
            ReportFlow.TRANSCRIPTION_RUN, decodeError, TranscriptionFailure.noTextReason(decodeError, hadAudio),
            mapOf("engine" to engine.name) +
                (if (hadAudio) mapOf("duration" to FunnelTracker.durationBucket(decodedSamples / 16)) else emptyMap()) +
                extra
        )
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
            TranscriptionResult.Error(context.getString(R.string.transcription_quiet_body), quiet = true)
        } else {
            TranscriptionResult.Error(context.getString(R.string.err_no_speech))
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

    /**
     * Decodes [fileUri] to 16 kHz mono PCM and hands it to [onChunk] as it is produced, so the
     * whole recording is never held in memory. Returns false when the file has no audio track, or when
     * decoding failed, in which case [onError] is told why.
     */
    private fun decodeAudio(
        fileUri: String,
        onProgress: (Float) -> Unit = {},
        onError: (Throwable) -> Unit = {},
        onChunk: (ShortArray, Int) -> Unit
    ): Boolean {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(fileUri)

            var audioTrackIndex = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true) {
                    audioTrackIndex = i
                    break
                }
            }
            if (audioTrackIndex < 0) return false

            extractor.selectTrack(audioTrackIndex)
            val format = extractor.getTrackFormat(audioTrackIndex)
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
            android.util.Log.d("TranscriptionService", "Audio: mime=$mime sampleRate=$sampleRate channels=$channelCount")
            val totalDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                format.getLong(MediaFormat.KEY_DURATION) else 0L

            // Prefer a software-only decoder — hardware decoders may be exhausted by ExoPlayer
            val codec = findSoftwareDecoder(mime) ?: MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var isEos = false
            var srcOffset = 0.0
            var ratio = sampleRate.toDouble() / 16000.0
            // Polls with nothing to hand out since the end of the input was queued; see DECODER_DRAIN_TRIES.
            var idleAfterEos = 0

            try {
                while (true) {
                    if (!isEos) {
                        val inputIndex = codec.dequeueInputBuffer(10_000)
                        if (inputIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inputIndex)!!
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                isEos = true
                            } else {
                                val sampleTimeUs = extractor.sampleTime
                                codec.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs, 0)
                                extractor.advance()
                                if (totalDurationUs > 0) onProgress((sampleTimeUs.toFloat() / totalDurationUs).coerceIn(0f, 1f))
                            }
                        }
                    }

                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    if (outputIndex >= 0) {
                        idleAfterEos = 0
                        val outputBuffer = codec.getOutputBuffer(outputIndex)!!
                        val shortBuf = outputBuffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val decoded = ShortArray(shortBuf.remaining())
                        shortBuf.get(decoded)

                        // Mix to mono
                        val frames = decoded.size / channelCount
                        val mono = if (channelCount > 1) {
                            ShortArray(frames) { i ->
                                var sum = 0L
                                for (ch in 0 until channelCount) sum += decoded[i * channelCount + ch]
                                (sum / channelCount).toShort()
                            }
                        } else decoded

                        val (resampled, nextOffset) = resampleByAveraging(mono, ratio, srcOffset)
                        srcOffset = nextOffset
                        if (resampled.isNotEmpty()) onChunk(resampled, resampled.size)

                        codec.releaseOutputBuffer(outputIndex, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // Some decoders only report the real PCM layout here (e.g. HE-AAC doubles the rate)
                        val outFormat = codec.outputFormat
                        if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                            channelCount = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            ratio = sampleRate.toDouble() / 16000.0
                        }
                    } else if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER && isEos) {
                        // The decoder still holds the tail (for a short recording: all of it) until it hands out
                        // the end-of-stream buffer. Stopping at the first empty poll lost that audio ("no_audio").
                        if (++idleAfterEos >= DECODER_DRAIN_TRIES) break
                    }
                }
            } finally {
                try { codec.stop() } catch (_: Exception) {}
                try { codec.release() } catch (_: Exception) {}
            }
            return true
        } catch (e: Exception) {
            android.util.Log.e("TranscriptionService", "decodeAudio failed", e)
            onError(e)
            return false
        } finally {
            extractor.release()
        }
    }

    /** Vosk path: stream the decoded audio into a Vosk recognizer and keep every sentence it finishes. */
    private fun decodeAndRecognize(
        fileUri: String,
        model: Model,
        onError: (Throwable) -> Unit,
        onDecoded: (Int) -> Unit = {},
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
