package com.kreativekoala.echonote.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A tap that opens another app (browser, email, Play) never crashes or does nothing when no such app is installed. */
class UiFeedbackTest {
    private val shown = mutableListOf<Int>()
    private val reported = mutableListOf<Pair<ReportFlow, ReportReason>>()
    private val original = UiFeedback.sink
    private val originalReport = UiFeedback.report

    @Before fun capture() {
        UiFeedback.sink = { _, res -> shown += res }
        UiFeedback.report = { flow, _, reason -> reported += flow to reason }
    }
    @After fun restore() { UiFeedback.sink = original; UiFeedback.report = originalReport }

    @Test fun anUnexpectedFailureIsShownAndReported() {
        UiFeedback.failure(mockk(relaxed = true), R.string.feedback_trim_failed, ReportFlow.PLAYBACK_TRIM, ReportReason.SETUP_FAILED)
        assertEquals(listOf(R.string.feedback_trim_failed), shown)
        assertEquals(listOf(ReportFlow.PLAYBACK_TRIM to ReportReason.SETUP_FAILED), reported)
    }

    @Test fun aBrokenReporterNeverHidesTheMessage() {
        UiFeedback.report = { _, _, _ -> throw IllegalStateException("reporter down") }
        UiFeedback.failure(mockk(relaxed = true), R.string.feedback_share_failed, ReportFlow.SHARE_EXPORT, ReportReason.EXCEPTION)
        assertEquals(listOf(R.string.feedback_share_failed), shown)
    }

    @Test fun noAppForTheIntentShowsAMessageInsteadOfCrashing() {
        val context = mockk<Context>()
        every { context.startActivity(any()) } throws mockk<ActivityNotFoundException>()
        assertFalse(UiFeedback.startActivity(context, mockk<Intent>(relaxed = true)))
        assertEquals(listOf(R.string.feedback_no_app), shown)
    }

    @Test fun aCustomMessageIsUsedWhenGiven() {
        val context = mockk<Context>()
        every { context.startActivity(any()) } throws mockk<ActivityNotFoundException>()
        UiFeedback.startActivity(context, mockk(relaxed = true), R.string.feedback_share_failed)
        assertEquals(listOf(R.string.feedback_share_failed), shown)
    }

    @Test fun anInstalledAppIsOpenedWithNoMessage() {
        val context = mockk<Context>(relaxed = true)
        val intent = mockk<Intent>(relaxed = true)
        assertTrue(UiFeedback.startActivity(context, intent))
        verify { context.startActivity(intent) }
        assertTrue(shown.isEmpty())
    }
}
