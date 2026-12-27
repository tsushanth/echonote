package com.kreativekoala.echonote.ui.playback

import com.kreativekoala.echonote.feedback.FeatureEvents
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/** Failure counts 2026-12-26: each editor outcome fires its step counter, including both failure paths. */
class EditorEventsTest {
    private val steps = mutableListOf<String>()

    @Before fun setUp() { FeatureEvents.observer = { steps += it } }
    @After fun tearDown() { FeatureEvents.observer = null }

    @Test fun aWrittenEditCountsSaved() = runBlocking {
        EditorEvents.write(EditorEvents.PARAGRAPH) { }
        assertEquals(listOf("editor_saved"), steps)
    }

    @Test fun aWriteThatThrowsCountsWriteFailureAndDoesNotCrash() = runBlocking {
        EditorEvents.write(EditorEvents.PLAIN) { throw IllegalStateException("disk full") }
        assertEquals(listOf("editor_save_fail_write"), steps)
    }

    @Test fun aRefusedEditCountsRejectedAndReturnsFalse() {
        assertFalse(EditorEvents.rejected(EditorEvents.PARAGRAPH))
        assertEquals(listOf("editor_save_fail_rejected"), steps)
    }

    @Test fun everyStepIsInTheFixedList() {
        listOf("editor_saved", "editor_save_fail_rejected", "editor_save_fail_write").forEach {
            assert(it in FeatureEvents.Steps.ALL) { it }
        }
    }
}
