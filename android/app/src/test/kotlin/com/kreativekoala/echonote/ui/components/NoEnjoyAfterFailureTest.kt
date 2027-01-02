package com.kreativekoala.echonote.ui.components

import android.app.Application
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/*
 * Fleet rule: no rating prompt after an error. CV85 release check: a failed transcription brought up "Is something not working?",
 * and "Enjoying ClearVoice?" appeared right after it was closed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NoEnjoyAfterFailureTest {
    @Before fun reset() = FailureReporter.resetFailedForTest()
    @After fun tearDown() = FailureReporter.resetFailedForTest()

    @Test fun offeredWhenCalmAndNothingFailed() = assertTrue(offerEnjoy(enjoyReady = true))

    @Test fun notOfferedWhenScreenIsBusy() = assertFalse(offerEnjoy(enjoyReady = false))

    @Test fun notOfferedAfterARealFailure() {
        FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, IllegalStateException("empty result"))
        assertFalse(offerEnjoy(enjoyReady = true))
    }

    @Test fun aCancellationDoesNotBlockIt() {
        FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, CancellationException("left the screen"))
        assertTrue(offerEnjoy(enjoyReady = true))
    }
}
