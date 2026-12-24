package com.kreativekoala.echonote.ui

import com.kreativekoala.echonote.ui.components.ENJOY_PLACEMENT_LIST
import com.kreativekoala.echonote.ui.components.ENJOY_PLACEMENT_TRANSCRIPT
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Enjoying ClearVoice?" is offered only at the settled rating moment, after the review ask, never while recording. */
class EnjoyPlacementTest {
    private val kotlin = File("src/main/kotlin/com/kreativekoala/echonote")

    @Test
    fun maybeShowOnlyFromAskForRatingWhenSettledAfterTheReviewAsk() {
        val callers = kotlin.walkTopDown().filter { it.extension == "kt" && it.readText().contains("Enjoy.maybeShow") }
            .map { it.name }.toSet()
        assertEquals(setOf("AskForRatingWhenSettled.kt"), callers)
        val text = File(kotlin, "ui/components/AskForRatingWhenSettled.kt").readText()
        assertTrue(text.indexOf("RatingKit.askIfPending(activity)") < text.indexOf("Enjoy.maybeShow"))
    }

    @Test
    fun successesCountedWhereRatingKitCountsThem() {
        for (f in listOf("ui/editing/EditorViewModel.kt", "ui/playback/PlayerViewModel.kt")) {
            assertTrue(f, File(kotlin, f).readText().contains("Enjoy.recordSuccess(context, \"transcript_ready\")"))
        }
    }

    /** A saved recording is an Enjoy success too (not a review moment), recorded in saveRecording, not while recording. */
    @Test
    fun savedRecordingCountsForEnjoyOnly() {
        val vm = File(kotlin, "ui/recording/RecordingViewModel.kt").readText()
        val save = vm.substring(vm.indexOf("fun saveRecording()"), vm.indexOf("fun discardRecording()"))
        assertTrue(save.contains("com.kreativekoala.enjoy.Enjoy.recordSuccess(context, \"recording_saved\")"))
        assertTrue(!vm.contains("RatingKit.recordSuccess"))
        assertTrue(vm.indexOf("Enjoy.recordSuccess") > vm.indexOf("fun saveRecording()"))
        val app = File(kotlin, "EchoNoteApplication.kt").readText()
        for (k in listOf("minSuccesses", "minDistinctDays", "totalSuccesses")) assertTrue(k, !app.contains(k))
    }

    @Test
    fun placementsAreValidIds() {
        for (p in listOf(ENJOY_PLACEMENT_LIST, ENJOY_PLACEMENT_TRANSCRIPT)) assertTrue(p, Regex("[a-z0-9_]{1,40}").matches(p))
    }
}
