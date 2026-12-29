package com.kreativekoala.echonote.service

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** [NO_ENGINE]: neither the Fast model nor an on-device recognizer for the language is on the phone; nothing is shown. */
enum class LiveStatus { OFF, STARTING, LISTENING, NO_MODEL, UNAVAILABLE, NOT_FOR_LANGUAGE, NO_ENGINE }

/** Which recognizer gives the live words: our Vosk Fast model, or the phone's on-device recognizer (Android 13+). */
enum class LiveEngine(val label: String) { VOSK("vosk"), ON_DEVICE("ondevice") }

data class LiveTranscriptState(val status: LiveStatus = LiveStatus.OFF, val text: String = "")

/**
 * Live words while recording. Engine order: the Vosk model that Fast transcription uses (fully ours, offline); else, on
 * Android 13+, the phone's ON-DEVICE speech recognizer ([OnDeviceLiveRecognizer], never the default recognizer, which may send
 * audio to a server) when it has the language installed.
 *
 * First recordings (2026-12-29): a new install has no Vosk model yet. [start] asks [FastModelPrefetcher] to download it (it
 * usually started at launch already) and, the moment it is on disk, the same recording switches to Vosk unless the on-device
 * engine is already showing words. While nothing can give words yet and the model is downloading, the live area shows the
 * existing "Getting ready..." line instead of nothing. Before this, a phone without the language installed for on-device
 * recognition never showed live words in its first recording (`live_unavailable` `language_not_installed`), and an on-device
 * engine that heard speech but gave no words (LAVA LZX419) failed silently; that now reports `live_failed` `no_words`.
 *
 * Safety contract: this class never touches the recorder and no public method throws. It opens its own 16 kHz AudioRecord only
 * after the recorder is running, only on Android 10+ (where apps may capture concurrently), and downloads nothing itself (the
 * prefetcher does, in the background). If anything fails it ends the live feature for that recording and the recording carries on.
 */
@Singleton
class LiveTranscriber @Inject constructor(
    @ApplicationContext private val context: Context,
    private val prefetch: FastModelPrefetcher,
) {
    private val _state = MutableStateFlow(LiveTranscriptState())
    val state: StateFlow<LiveTranscriptState> = _state

    private val lock = Any()
    private var generation = 0
    private var session: LiveTranscriptSession? = null
    private var currentEngine: LiveEngine? = null
    private var shownThisRecording = false

    // The recording in progress (all guarded by [lock]).
    private var active = false
    private var language: TranscriptionLanguage? = null
    private var silenced: () -> Boolean = { false }
    private var paused = false
    /** Waiting for the Fast model to land, so Vosk can take over in this recording. */
    private var waitingForModel = false
    /** Why the on-device engine could not run, kept until we know whether Vosk arrives in time. */
    private var pendingReason: String? = null
    /** A live_failed / live_unavailable outcome was already logged for this recording. */
    private var outcomeLogged = false

    init {
        prefetch.core.addListener { lang, ok -> onModelResult(lang, ok) }
    }

    /** True when the language's Vosk model is already on disk (same check as Fast transcription). */
    fun isModelOnDisk(language: TranscriptionLanguage): Boolean = try {
        language.hasVosk && File(context.filesDir, language.modelDirName).let { it.exists() && it.listFiles()?.isNotEmpty() == true }
    } catch (_: Throwable) { false }

    /**
     * [recorderSilenced] reports whether Android is currently feeding the recorder silence; the on-device engine stops itself
     * the moment it is true (see [OnDeviceLiveRecognizer]).
     */
    fun start(language: TranscriptionLanguage, recorderSilenced: () -> Boolean = { false }) {
        try {
            val gen: Int
            synchronized(lock) {
                stopLocked()
                gen = ++generation
                shownThisRecording = false
                active = true
                this.language = language
                silenced = recorderSilenced
                paused = false
                waitingForModel = false
                pendingReason = null
                outcomeLogged = false
                currentEngine = null
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                logUnavailable("old_android")
                _state.value = LiveTranscriptState(LiveStatus.UNAVAILABLE); return
            }
            val onDisk = isModelOnDisk(language)
            // Start (or resume) the Fast model download now, so it can take over live words in this very recording.
            val pre = if (!onDisk) safeRequest(language) else FastModelPrefetchCore.State.READY
            val plan = LivePlan.choose(
                modelOnDisk = onDisk || pre == FastModelPrefetchCore.State.READY,
                onDeviceAvailable = OnDeviceLiveRecognizer.deviceHasIt(context),
                modelDownloading = pre == FastModelPrefetchCore.State.RUNNING,
            )
            when (plan) {
                LivePlan.Choice.VOSK -> launch(gen, LiveEngine.VOSK)
                LivePlan.Choice.ON_DEVICE -> launch(gen, LiveEngine.ON_DEVICE)
                LivePlan.Choice.WAIT_FOR_MODEL -> synchronized(lock) {
                    if (gen != generation) return
                    waitingForModel = true
                    _state.value = LiveTranscriptState(LiveStatus.STARTING)
                }
                LivePlan.Choice.NONE -> {
                    logUnavailable(if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) "no_model_below_13" else "no_model_no_recognizer")
                    _state.value = LiveTranscriptState(LiveStatus.NO_ENGINE)
                }
            }
        } catch (e: Throwable) {
            FailureReporter.failure(ReportFlow.TRANSCRIPTION_LIVE, e, ReportReason.EXCEPTION, mapOf("stage" to "start"))
            _state.value = LiveTranscriptState(LiveStatus.UNAVAILABLE)
        }
    }

    private fun safeRequest(language: TranscriptionLanguage): FastModelPrefetchCore.State =
        try { prefetch.request(language) } catch (_: Throwable) { FastModelPrefetchCore.State.FAILED }

    private fun launch(gen: Int, engine: LiveEngine) {
        synchronized(lock) {
            if (gen != generation) return
            currentEngine = engine
            _state.value = LiveTranscriptState(LiveStatus.STARTING)
        }
        val lang = synchronized(lock) { language } ?: return
        val silencedFn = synchronized(lock) { silenced }
        val loader = Thread({ load(lang, gen, engine, silencedFn) }, "live-load")
        loader.priority = Thread.MIN_PRIORITY + 1
        loader.isDaemon = true
        loader.setUncaughtExceptionHandler { _, e -> failIfCurrent(gen, e, "load") }
        loader.start()
    }

    /** The prefetcher finished for [lang]: switch this recording to Vosk, or give up waiting. */
    private fun onModelResult(lang: TranscriptionLanguage, ok: Boolean) {
        try {
            var switchGen = -1
            var unavailable: String? = null
            synchronized(lock) {
                if (!active || language != lang) return
                val decision = LivePlan.onModel(ok, currentEngine == LiveEngine.VOSK && !waitingForModel, shownThisRecording, waitingForModel)
                when (decision) {
                    LivePlan.ModelDecision.SWITCH_TO_VOSK -> {
                        stopLocked()
                        switchGen = ++generation // callbacks of the replaced session are ignored from here on
                        waitingForModel = false
                    }
                    LivePlan.ModelDecision.GIVE_UP -> {
                        waitingForModel = false
                        if (!outcomeLogged) unavailable = pendingReason ?: "model_download_failed"
                        if (_state.value.status == LiveStatus.STARTING) _state.value = LiveTranscriptState(LiveStatus.NO_ENGINE)
                    }
                    LivePlan.ModelDecision.KEEP -> Unit
                }
            }
            if (switchGen >= 0) launch(switchGen, LiveEngine.VOSK)
            unavailable?.let { logUnavailable(it) }
        } catch (_: Throwable) {}
    }

    fun setPaused(paused: Boolean) {
        try { synchronized(lock) { this.paused = paused; session?.setPaused(paused) } } catch (_: Throwable) {}
    }

    fun stop() {
        try {
            var unavailable: String? = null
            synchronized(lock) {
                // The recording ended while we were still waiting for the Fast model: say why there were no live words.
                if (active && waitingForModel && !outcomeLogged && !shownThisRecording) unavailable = pendingReason ?: "model_not_ready"
                generation++; stopLocked()
                active = false; waitingForModel = false; language = null
            }
            unavailable?.let { logUnavailable(it) }
            _state.value = LiveTranscriptState()
        } catch (_: Throwable) {}
    }

    private fun stopLocked() {
        session?.stop()
        session = null
    }

    private fun logUnavailable(reason: String) {
        synchronized(lock) { outcomeLogged = true }
        Funnel.liveUnavailable(reason)
    }

    private fun failIfCurrent(gen: Int, cause: Throwable, stage: String) {
        val engine: LiveEngine?
        val downloading: Boolean
        synchronized(lock) {
            if (gen != generation) return // that recording is over, or another engine took over: nothing the user can notice
            stopLocked()
            engine = currentEngine
            downloading = language?.let { prefetch.core.state(it) == FastModelPrefetchCore.State.RUNNING } == true
        }
        val reason = (cause as? OnDeviceLiveRecognizer.LiveEngineException)?.reason ?: stage
        // A phone without the language installed is not a failure. If the Fast model is on its way, wait for it ("Getting
        // ready..."); otherwise show nothing, as when no engine exists.
        if (engine == LiveEngine.ON_DEVICE && stage == "load" && reason in NOT_THERE) {
            if (downloading) {
                synchronized(lock) {
                    if (gen != generation) return
                    waitingForModel = true
                    pendingReason = reason
                    currentEngine = null
                }
                _state.value = LiveTranscriptState(LiveStatus.STARTING)
                return
            }
            logUnavailable(reason)
            _state.value = LiveTranscriptState(LiveStatus.NO_ENGINE)
            return
        }
        synchronized(lock) {
            outcomeLogged = true
            // A broken on-device session can still be replaced by Vosk when the model lands during this recording.
            if (engine == LiveEngine.ON_DEVICE && downloading && gen == generation) { waitingForModel = true; currentEngine = null }
        }
        Funnel.liveFailed(engine?.label ?: "unknown", reason)
        FailureReporter.failure(
            ReportFlow.TRANSCRIPTION_LIVE, cause, ReportReason.EXCEPTION,
            mapOf("stage" to stage, "engine" to (engine?.label ?: "unknown"), "reason" to reason)
        )
        _state.value = LiveTranscriptState(LiveStatus.UNAVAILABLE)
    }

    private fun onTextIfCurrent(gen: Int, text: String) {
        var first = false
        var engine: LiveEngine? = null
        synchronized(lock) {
            if (gen != generation) return
            _state.value = LiveTranscriptState(LiveStatus.LISTENING, text)
            if (text.isNotBlank() && !shownThisRecording) { shownThisRecording = true; first = true; engine = currentEngine }
        }
        if (first) Funnel.liveWordsShown(engine?.label ?: "unknown")
    }

    /** The engine heard about [NoWordsWatch.LOUD_MS_LIMIT] of speech and gave no word: report it (once per session). */
    private fun onNoWords(gen: Int) {
        val engine: LiveEngine?
        synchronized(lock) {
            if (gen != generation || shownThisRecording) return
            engine = currentEngine
            outcomeLogged = true
        }
        val label = engine?.label ?: "unknown"
        com.kreativekoala.echonote.lifecycle.InstallSteps.liveNoWords(label)
        Funnel.liveFailed(label, "no_words")
        FailureReporter.failure(ReportFlow.TRANSCRIPTION_LIVE, null, ReportReason.EMPTY_RESULT, mapOf("stage" to "session", "engine" to label, "reason" to "no_words"))
        // The session keeps running (words may still come); the Fast model takes over when it lands (see onModelResult).
        synchronized(lock) { language }?.let { safeRequest(it) }
    }

    private fun load(language: TranscriptionLanguage, gen: Int, engine: LiveEngine, recorderSilenced: () -> Boolean) {
        var model: Model? = null
        try {
            val inner: LiveRecognizer = when (engine) {
                LiveEngine.VOSK -> {
                    val m = Model(File(context.filesDir, language.modelDirName).absolutePath)
                    model = m
                    VoskLiveRecognizer(Recognizer(m, SAMPLE_RATE.toFloat()))
                }
                LiveEngine.ON_DEVICE -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) throw IllegalStateException("needs Android 13")
                    OnDeviceLiveRecognizer.open(context, language.bcp47Tag, recorderSilenced)
                }
            }
            val recognizer = WatchedRecognizer(inner, NoWordsWatch()) { onNoWords(gen) }
            val source = AudioRecordSource()
            val ownedModel = model
            val s = LiveTranscriptSession(
                source = source,
                recognizer = recognizer,
                accumulator = LiveTranscriptAccumulator(),
                onText = { text -> onTextIfCurrent(gen, text) },
                onFailed = { failIfCurrent(gen, it, "session") },
                onClosed = { try { ownedModel?.close() } catch (_: Throwable) {} }
            )
            synchronized(lock) {
                if (gen != generation) {
                    // Recording ended (or another engine took over) while the model loaded: never open the microphone.
                    recognizer.close(); model?.close(); return
                }
                session = s
                model = null // ownership moved to the session
                if (paused) s.setPaused(true)
                s.start()    // only spawns threads; inside the lock so stop() cannot slip in before it
                _state.value = LiveTranscriptState(LiveStatus.LISTENING)
            }
            Funnel.liveStarted(engine.label)
        } catch (e: Throwable) {   // includes OutOfMemoryError from loading the model
            try { model?.close() } catch (_: Throwable) {}
            failIfCurrent(gen, e, "load")
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        /** On-device engine reasons that mean "not on this phone" rather than "broke". */
        private val NOT_THERE = setOf("no_recognizer", "language_not_installed", "no_support_answer") +
            setOf("support_language", "support_client", "support_other", "support_server", "support_create")
    }
}

/** Pure decisions of [LiveTranscriber] (unit tested). */
object LivePlan {
    enum class Choice { VOSK, ON_DEVICE, WAIT_FOR_MODEL, NONE }
    enum class ModelDecision { SWITCH_TO_VOSK, GIVE_UP, KEEP }

    fun choose(modelOnDisk: Boolean, onDeviceAvailable: Boolean, modelDownloading: Boolean): Choice = when {
        modelOnDisk -> Choice.VOSK
        onDeviceAvailable -> Choice.ON_DEVICE
        modelDownloading -> Choice.WAIT_FOR_MODEL
        else -> Choice.NONE
    }

    /**
     * The Fast model download finished ([ok]) or failed during a recording. Switch to Vosk unless Vosk already runs or the
     * on-device engine is already showing words; on failure stop waiting.
     */
    fun onModel(ok: Boolean, voskRunning: Boolean, wordsShown: Boolean, waiting: Boolean): ModelDecision = when {
        ok && !voskRunning && !wordsShown -> ModelDecision.SWITCH_TO_VOSK
        !ok && waiting -> ModelDecision.GIVE_UP
        else -> ModelDecision.KEEP
    }
}

/**
 * Notices an engine that hears speech but gives no words: after [LOUD_MS_LIMIT] ms of audio louder than [LOUD_DBFS] with no
 * text at all, [onChunk] returns true once. Text at any point disarms it.
 */
class NoWordsWatch(private val loudDbfs: Double = LOUD_DBFS, private val loudMsLimit: Long = LOUD_MS_LIMIT) {
    private var loudMs = 0L
    private var done = false

    fun onChunk(buf: ByteArray, len: Int, text: String): Boolean {
        if (done) return false
        if (text.isNotBlank()) { done = true; return false }
        if (len < 2) return false
        if (dbfs(buf, len) >= loudDbfs) loudMs += len / 32 // 16 kHz, 16-bit mono: 32 bytes per ms
        if (loudMs >= loudMsLimit) { done = true; return true }
        return false
    }

    companion object {
        const val LOUD_DBFS = -42.0
        const val LOUD_MS_LIMIT = 12_000L

        /** RMS level of 16-bit little-endian PCM in dBFS (-120 for silence). */
        fun dbfs(buf: ByteArray, len: Int): Double {
            var sum = 0.0
            var n = 0
            var i = 0
            while (i + 1 < len) {
                val v = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toDouble()
                sum += v * v; n++; i += 2
            }
            if (n == 0 || sum == 0.0) return -120.0
            return 20 * kotlin.math.log10(kotlin.math.sqrt(sum / n) / 32768.0)
        }
    }
}

/** Passes everything to [inner] and asks [watch] about every chunk; calls [onStall] once when it fires. */
internal class WatchedRecognizer(
    private val inner: LiveRecognizer,
    private val watch: NoWordsWatch,
    private val onStall: () -> Unit,
) : LiveRecognizer {
    override fun accept(buf: ByteArray, len: Int): LiveHypothesis {
        val h = inner.accept(buf, len)
        if (try { watch.onChunk(buf, len, h.text) } catch (_: Throwable) { false }) try { onStall() } catch (_: Throwable) {}
        return h
    }
    override fun close() = inner.close()
    override fun abort() = inner.abort()
}

private class VoskLiveRecognizer(private val r: Recognizer) : LiveRecognizer {
    override fun accept(buf: ByteArray, len: Int): LiveHypothesis =
        if (r.acceptWaveForm(buf, len)) LiveHypothesis(parseVoskText(r.result, "text"), true)
        else LiveHypothesis(parseVoskText(r.partialResult, "partial"), false)

    override fun close() = r.close()
}

/** A second, independent capture of the microphone. Never shares or alters the recorder's stream. */
private class AudioRecordSource : LiveAudioSource {
    private var rec: AudioRecord? = null

    override fun start() {
        val min = AudioRecord.getMinBufferSize(
            LiveTranscriber.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        check(min > 0) { "no buffer size" }
        val size = maxOf(min * 4, LiveTranscriber.SAMPLE_RATE * 2) // at least 1 s of 16-bit audio
        val r = rec ?: AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, LiveTranscriber.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size
        ).also { rec = it }
        check(r.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord not initialized" }
        r.startRecording()
        check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "microphone busy" }
    }

    override fun read(buf: ByteArray): Int = rec?.read(buf, 0, buf.size) ?: -1
    override fun stop() { rec?.stop() }
    override fun release() { rec?.release(); rec = null }
}
