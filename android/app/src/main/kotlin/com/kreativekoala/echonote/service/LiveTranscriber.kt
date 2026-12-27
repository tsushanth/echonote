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
 * Live words while recording. Engine order: the Vosk model that Fast transcription already downloaded (fully ours, offline);
 * else, on Android 13+, the phone's ON-DEVICE speech recognizer ([OnDeviceLiveRecognizer], never the default recognizer, which
 * may send audio to a server) when it has the language installed; else nothing is shown.
 *
 * Safety contract: this class never touches the recorder and no public method throws. It opens its own
 * 16 kHz AudioRecord only after the recorder is running, only on Android 10+ (where apps may capture
 * concurrently), and never downloads anything. If anything fails it ends the live feature for that
 * recording and the recording carries on.
 */
@Singleton
class LiveTranscriber @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val _state = MutableStateFlow(LiveTranscriptState())
    val state: StateFlow<LiveTranscriptState> = _state

    private val lock = Any()
    private var generation = 0
    private var session: LiveTranscriptSession? = null
    private var currentEngine: LiveEngine? = null
    private var shownThisRecording = false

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
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                Funnel.liveUnavailable("old_android")
                _state.value = LiveTranscriptState(LiveStatus.UNAVAILABLE); return
            }
            val engine = when {
                isModelOnDisk(language) -> LiveEngine.VOSK
                OnDeviceLiveRecognizer.deviceHasIt(context) -> LiveEngine.ON_DEVICE
                else -> {
                    Funnel.liveUnavailable(if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) "no_model_below_13" else "no_model_no_recognizer")
                    _state.value = LiveTranscriptState(LiveStatus.NO_ENGINE); return
                }
            }
            _state.value = LiveTranscriptState(LiveStatus.STARTING)
            val loader = Thread({ load(language, gen, engine, recorderSilenced) }, "live-load")
            loader.priority = Thread.MIN_PRIORITY + 1
            loader.isDaemon = true
            loader.setUncaughtExceptionHandler { _, e -> failIfCurrent(gen, e, "load") }
            loader.start()
        } catch (e: Throwable) {
            FailureReporter.failure(ReportFlow.TRANSCRIPTION_LIVE, e, ReportReason.EXCEPTION, mapOf("stage" to "start"))
            _state.value = LiveTranscriptState(LiveStatus.UNAVAILABLE)
        }
    }

    fun setPaused(paused: Boolean) {
        try { synchronized(lock) { session?.setPaused(paused) } } catch (_: Throwable) {}
    }

    fun stop() {
        try {
            synchronized(lock) { generation++; stopLocked() }
            _state.value = LiveTranscriptState()
        } catch (_: Throwable) {}
    }

    private fun stopLocked() {
        session?.stop()
        session = null
    }

    private fun failIfCurrent(gen: Int, cause: Throwable, stage: String) {
        val engine: LiveEngine?
        synchronized(lock) {
            if (gen != generation) return // that recording is over: nothing the user can notice
            stopLocked()
            engine = currentEngine
        }
        val reason = (cause as? OnDeviceLiveRecognizer.LiveEngineException)?.reason ?: stage
        // A phone without the language installed is not a failure: show nothing, as when no engine exists.
        if (engine == LiveEngine.ON_DEVICE && stage == "load" && reason in NOT_THERE) {
            Funnel.liveUnavailable(reason)
            _state.value = LiveTranscriptState(LiveStatus.NO_ENGINE)
            return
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

    private fun load(language: TranscriptionLanguage, gen: Int, engine: LiveEngine, recorderSilenced: () -> Boolean) {
        var model: Model? = null
        synchronized(lock) { if (gen == generation) currentEngine = engine }
        try {
            val recognizer: LiveRecognizer = when (engine) {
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
                    // Recording ended while the model loaded: never open the microphone.
                    recognizer.close(); model?.close(); return
                }
                session = s
                model = null // ownership moved to the session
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
