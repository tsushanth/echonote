package com.kreativekoala.echonote.ui.playback

import com.kreativekoala.echonote.feedback.FeatureEvents
import com.kreativekoala.echonote.service.Funnel
import kotlinx.coroutines.CancellationException

/**
 * Transcript editor outcomes (owner 2026-12-26, failure counts): editor_saved / editor_save_fail to analytics (closed labels)
 * and the id-free daily counters step.editor_saved / step.editor_save_fail_rejected / step.editor_save_fail_write.
 * Never the transcript text.
 */
object EditorEvents {
    const val PARAGRAPH = "paragraph"
    const val PLAIN = "plain"

    /** The edit was refused before writing (blank text, stale range, transcription running). Returns false for the caller. */
    fun rejected(kind: String): Boolean {
        failed(kind, "rejected")
        return false
    }

    /** Runs the database write; counts editor_saved when it returns, editor_save_fail (write) when it throws. */
    suspend fun write(kind: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            failed(kind, "write")
            return
        }
        Funnel.editorSaved(kind)
        FeatureEvents.step(FeatureEvents.Steps.EDITOR_SAVED)
    }

    private fun failed(kind: String, reason: String) {
        Funnel.editorSaveFailed(kind, reason)
        FeatureEvents.step(FeatureEvents.Steps.editorFail(reason))
    }
}
