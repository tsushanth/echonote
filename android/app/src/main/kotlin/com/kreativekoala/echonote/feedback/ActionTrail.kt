package com.kreativekoala.echonote.feedback

import com.kreativekoala.echonote.service.TranscriptionResult
import com.kreativekoala.enjoy.SessionTrail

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

    /** Ends a transcription [timer] with the result's fixed code (TranscriptionResult.Error.code), never its message. */
    fun transcription(timer: SessionTrail.Timer, result: TranscriptionResult) {
        when (result) {
            is TranscriptionResult.Success -> timer.ok()
            is TranscriptionResult.Error -> timer.failed(result.code)
        }
    }
}
