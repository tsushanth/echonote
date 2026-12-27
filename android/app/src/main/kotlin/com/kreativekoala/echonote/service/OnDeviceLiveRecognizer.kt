package com.kreativekoala.echonote.service

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live words from the phone's ON-DEVICE speech recognizer (Android 13+), for recordings where the Fast (Vosk) model is not
 * downloaded yet, e.g. a new user's first recording.
 *
 * Privacy: only [SpeechRecognizer.createOnDeviceSpeechRecognizer] is used. The default recognizer
 * ([SpeechRecognizer.createSpeechRecognizer]) is never used, because Android documents that it is "likely to stream audio to
 * remote servers" and EXTRA_PREFER_OFFLINE is only a hint. Same rule as voice search ([com.kreativekoala.echonote.search.VoiceQueryInput]).
 *
 * Audio: the recognizer does NOT open the microphone itself. It reads the 16 kHz PCM that [LiveTranscriber] already captures
 * (same app, a second capture that never touches the recorder) through a pipe (RecognizerIntent.EXTRA_AUDIO_SOURCE) in one
 * segmented session that ends when the pipe is closed.
 *
 * Recording safety: if the recognizer ignored the pipe and opened the microphone, Android could silence the recorder. A main
 * thread check every [GUARD_MS] asks [recorderSilenced]; the first time it is true the recognizer is destroyed at once and this
 * session fails (the recording carries on, the live area shows the existing "stopped" line).
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class OnDeviceLiveRecognizer private constructor(
    private val main: Handler,
    private val recorderSilenced: () -> Boolean,
) : LiveRecognizer {

    private var recognizer: SpeechRecognizer? = null   // main thread only
    private var readSide: ParcelFileDescriptor? = null // main thread only
    private var out: OutputStream? = null              // recognize thread only (after start)

    @Volatile private var partial = ""
    private val finals = ConcurrentLinkedQueue<String>()
    @Volatile private var error: String? = null
    private val closed = AtomicBoolean(false)

    private val guard = object : Runnable {
        override fun run() {
            if (closed.get()) return
            val silenced = try { recorderSilenced() } catch (_: Throwable) { false }
            if (silenced) {
                error = REASON_SILENCED
                destroyOnMain()
                return
            }
            main.postDelayed(this, GUARD_MS)
        }
    }

    override fun accept(buf: ByteArray, len: Int): LiveHypothesis {
        error?.let { throw LiveEngineException(it) }
        try {
            out?.write(buf, 0, len)
        } catch (e: IOException) {
            throw LiveEngineException(error ?: REASON_PIPE)
        }
        val f = finals.poll()
        return if (f != null) LiveHypothesis(f, true) else LiveHypothesis(partial, false)
    }

    /** Ends the session from any thread: no more audio, recognizer destroyed on the main thread. */
    override fun abort() {
        try { out?.close() } catch (_: Throwable) {}
        destroyOnMain()
    }

    override fun close() = abort()

    private fun destroyOnMain() {
        if (!closed.compareAndSet(false, true)) return
        main.post {
            main.removeCallbacks(guard)
            try { recognizer?.cancel() } catch (_: Throwable) {}
            try { recognizer?.destroy() } catch (_: Throwable) {}
            recognizer = null
            try { readSide?.close() } catch (_: Throwable) {}
            readSide = null
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
        override fun onPartialResults(partialResults: Bundle?) {
            first(partialResults)?.let { partial = it }
        }
        override fun onSegmentResults(segmentResults: Bundle) {
            partial = ""
            first(segmentResults)?.takeIf { it.isNotBlank() }?.let { finals.add(it) }
        }
        override fun onResults(results: Bundle?) {
            partial = ""
            first(results)?.takeIf { it.isNotBlank() }?.let { finals.add(it) }
        }
        override fun onEndOfSegmentedSession() {
            if (!closed.get()) error = REASON_ENDED
        }
        override fun onError(code: Int) {
            // No speech in a segment is not a failure of the session.
            if (code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) return
            error = errorReason(code)
        }
    }

    private fun first(b: Bundle?): String? =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()

    class LiveEngineException(val reason: String) : IllegalStateException("on-device live: $reason")

    companion object {
        const val GUARD_MS = 500L
        const val REASON_SILENCED = "recorder_silenced"
        const val REASON_PIPE = "pipe"
        const val REASON_ENDED = "ended"
        private const val SUPPORT_TIMEOUT_S = 3L

        /** Android 13+ and an on-device recognizer installed. Cheap; any thread. */
        fun deviceHasIt(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                try { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) } catch (_: Throwable) { false }

        fun errorReason(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_AUDIO -> "audio"
            SpeechRecognizer.ERROR_CLIENT -> "client"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "permission"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "busy"
            SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "server"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "language"
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "too_many"
            else -> "other"
        }

        /**
         * Matches the transcription language against the recognizer's installed on-device languages: exact tag first, then
         * the same base language ("en-US" accepts "en-GB" only when no "en-US" is listed). Null = not installed.
         */
        fun pickInstalledTag(wanted: String, installed: List<String>): String? {
            if (installed.isEmpty()) return null
            installed.firstOrNull { it.equals(wanted, ignoreCase = true) }?.let { return it }
            val base = wanted.substringBefore('-').lowercase()
            return installed.firstOrNull { it.substringBefore('-').lowercase() == base }
        }

        /**
         * Blocks the calling (background) thread while the main thread checks language support and starts the session.
         * Returns the running recognizer, or throws [LiveEngineException] with a closed reason:
         * `no_recognizer`, `language_not_installed`, `no_support_answer`, or a start error.
         */
        fun open(context: Context, languageTag: String, recorderSilenced: () -> Boolean): OnDeviceLiveRecognizer {
            if (!deviceHasIt(context)) throw LiveEngineException("no_recognizer")
            val main = Handler(Looper.getMainLooper())
            val engine = OnDeviceLiveRecognizer(main, recorderSilenced)

            // 1) Which languages are installed for on-device use (no download is ever started).
            val supportLatch = CountDownLatch(1)
            var installed: List<String>? = null
            var supportError: String? = null
            val inline = Executor { it.run() }
            main.post {
                try {
                    val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    engine.recognizer = r
                    r.checkRecognitionSupport(baseIntent(languageTag), inline, object : RecognitionSupportCallback {
                        override fun onSupportResult(s: RecognitionSupport) {
                            installed = s.installedOnDeviceLanguages
                            supportLatch.countDown()
                        }
                        override fun onError(code: Int) {
                            supportError = errorReason(code)
                            supportLatch.countDown()
                        }
                    })
                } catch (e: Throwable) {
                    supportError = "create"
                    supportLatch.countDown()
                }
            }
            if (!supportLatch.await(SUPPORT_TIMEOUT_S, TimeUnit.SECONDS)) {
                engine.destroyOnMain(); throw LiveEngineException("no_support_answer")
            }
            supportError?.let { engine.destroyOnMain(); throw LiveEngineException("support_$it") }
            val tag = pickInstalledTag(languageTag, installed.orEmpty())
                ?: run { engine.destroyOnMain(); throw LiveEngineException("language_not_installed") }

            // 2) Start one segmented session fed from a pipe.
            val pipe = ParcelFileDescriptor.createPipe()
            engine.out = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            val startLatch = CountDownLatch(1)
            var startError: String? = null
            main.post {
                try {
                    val r = engine.recognizer ?: throw IllegalStateException("gone")
                    engine.readSide = pipe[0]
                    r.setRecognitionListener(engine.listener)
                    r.startListening(baseIntent(tag).apply {
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, LiveTranscriber.SAMPLE_RATE)
                        putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                    })
                    main.postDelayed(engine.guard, GUARD_MS)
                } catch (e: Throwable) {
                    startError = "start"
                }
                startLatch.countDown()
            }
            startLatch.await(SUPPORT_TIMEOUT_S, TimeUnit.SECONDS)
            startError?.let { engine.abort(); throw LiveEngineException(it) }
            return engine
        }

        private fun baseIntent(tag: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
    }
}
