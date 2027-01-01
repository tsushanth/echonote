package com.kreativekoala.echonote.feedback

import com.kreativekoala.echonote.service.TranscriptionResult
import com.kreativekoala.enjoy.SessionTrail
import java.util.Locale

/**
 * The action ids ClearVoice records in RatingKit's [SessionTrail] (owner request 2026-12-29), so an "Enjoying ClearVoice?" Yes
 * or No says what the person just hit: last action, its outcome, its error code, how long it took, plus the install hash.
 * Ids and fixed codes only: never audio, transcript words, titles, file names, typed text, a name or an email.
 *
 * Where each one ends:
 *  - [RECORD]: AudioRecorderService (start / stop failures, fatal write error) and RecordingViewModel (saved, discarded, cancelled).
 *    Always duration 0: a recording's length is not a wait and would swamp slowest_wait_s_session.
 *  - [MODEL_DOWNLOAD]: FunnelTracker.trackModelDownload, the one wrapper around every model download.
 *  - [LIVE_WORDS]: FunnelTracker live_* events (words shown, failed, not available).
 *  - [IMPORT]: SharedAudioImporter.import (file picker and share sheet).
 *  - [TRANSCRIBE]: TranscriptionRunner and the editor's transcribe button.
 *  - [TRANSCRIPT_EDIT]: FunnelTracker editor_saved / editor_save_fail (ok, or failed with `rejected` / `write`).
 *
 * [SessionTrail.record] is memory only (a 5-slot ring), so none of these points do any disk or network work.
 *
 * [context] is the Enjoy context provider: the SessionTrail snapshot plus the last transcription's facts ([TRANSCRIBE_KEYS]).
 * A wait alone cannot say whether a run was slow (h-cb4e2a571f, 2027-01-01: a No 12 s after a 137.6 s transcription on a
 * Galaxy A14, with no way to tell a slow run of a short recording from a normal run of a long one), so the recording's length
 * and the engine that ran ride along. Timings and a fixed engine id only.
 */
object ActionTrail {
    const val RECORD = "record"
    const val MODEL_DOWNLOAD = "model_download"
    const val LIVE_WORDS = "live_words"
    const val IMPORT = "import"
    const val TRANSCRIBE = "transcribe"
    const val TRANSCRIPT_EDIT = "transcript_edit"

    /** Live words were on but nothing on this phone could give them (fixed outcome id, `[a-z_]{1,20}`). */
    const val NOT_AVAILABLE = "not_available"

    /** Extra keys [context] adds for the last transcription of this process (none before the first one ends). */
    const val KEY_AUDIO_S = "transcribe_audio_s"
    const val KEY_WAIT_S = "transcribe_wait_s"
    const val KEY_ENGINE = "transcribe_engine"
    val TRANSCRIBE_KEYS = listOf(KEY_AUDIO_S, KEY_WAIT_S, KEY_ENGINE)

    @Volatile private var lastTranscribe: Map<String, String> = emptyMap()

    /** Starts timing a transcription of a recording [recordingMs] long (negative or 0 when unknown). */
    fun startTranscription(recordingMs: Long): Transcription =
        Transcription(SessionTrail.start(TRANSCRIBE), System.nanoTime(), recordingMs)

    /** One transcription run: ends once, in SessionTrail and in the facts [context] adds. */
    class Transcription internal constructor(
        private val timer: SessionTrail.Timer,
        private val startNs: Long,
        private val recordingMs: Long,
    ) {
        /** Ends with the result's fixed code (TranscriptionResult.Error.code), never its message. */
        fun end(result: TranscriptionResult) {
            transcription(timer, result)
            remember(waitMs(), (result as? TranscriptionResult.Success)?.engine?.name?.lowercase(Locale.US))
        }

        fun cancelled() {
            timer.cancelled()
            remember(waitMs(), null)
        }

        private fun waitMs() = (System.nanoTime() - startNs) / 1_000_000L

        private fun remember(waitMs: Long, engine: String?) {
            val m = LinkedHashMap<String, String>()
            if (recordingMs > 0) m[KEY_AUDIO_S] = ((recordingMs + 500) / 1000).toString()
            m[KEY_WAIT_S] = secs(waitMs)
            if (engine != null) m[KEY_ENGINE] = engine
            lastTranscribe = m
        }
    }

    /** Ends a transcription [timer] with the result's fixed code (TranscriptionResult.Error.code), never its message. */
    fun transcription(timer: SessionTrail.Timer, result: TranscriptionResult) {
        when (result) {
            is TranscriptionResult.Success -> timer.ok()
            is TranscriptionResult.Error -> timer.failed(result.code)
        }
    }

    /** The Enjoy context provider: SessionTrail's keys first (the kit keeps at most 25 params), then [TRANSCRIBE_KEYS]. */
    fun context(): Map<String, String> = SessionTrail.snapshot() + lastTranscribe

    internal fun resetForTest() { lastTranscribe = emptyMap() }

    /** Seconds with one decimal ("12.3"), like SessionTrail's last_duration_s, without Locale-dependent formatting. */
    private fun secs(ms: Long): String {
        val tenths = (maxOf(ms, 0L) + 50) / 100
        return "${tenths / 10}.${tenths % 10}"
    }
}
