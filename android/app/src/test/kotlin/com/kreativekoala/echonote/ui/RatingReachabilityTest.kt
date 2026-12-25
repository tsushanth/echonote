package com.kreativekoala.echonote.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A finished transcript is remembered where it finishes and asked about where the user can see it. */
class RatingReachabilityTest {
    private fun text(path: String) = File("src/main/kotlin/com/kreativekoala/echonote/$path").readText()

    @Test
    fun theViewModelsRememberTheSuccessInsteadOfEmittingToOneScreen() {
        // The player's transcription runs in TranscriptionRunner (application scope) since 1.15.22.
        assertTrue(text("service/TranscriptionRunner.kt").contains("RatingKit.recordSuccess(context)"))
        assertTrue(text("ui/editing/EditorViewModel.kt").contains("RatingKit.recordSuccess(context)"))
        assertFalse(text("ui/playback/PlayerViewModel.kt").contains("triggerReview"))
    }

    @Test
    fun playerAndListAsk() {
        assertTrue(text("ui/playback/PlaybackScreen.kt").contains("AskForRatingWhenSettled("))
        assertTrue(text("ui/navigation/EchoNoteNavigation.kt").contains("AskForRatingWhenSettled("))
        assertFalse(text("ui/recording/RecordingScreen.kt").contains("AskForRatingWhenSettled"))
    }
}
