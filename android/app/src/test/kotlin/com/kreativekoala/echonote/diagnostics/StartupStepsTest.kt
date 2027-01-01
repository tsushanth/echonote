package com.kreativekoala.echonote.diagnostics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * h-650ec32618: a Play ANR at launch (realme C51, v79) showed the main thread at the end of EchoNoteApplication.onCreate and
 * nothing about which step had taken the time. A slow start now reports the slowest step and the per-step times.
 */
class StartupStepsTest {
    private var now = 1_000L
    private fun steps() = StartupSteps { now }

    @Test
    fun aNormalStartReportsNothing() {
        val s = steps()
        now += 300; s.mark("hilt")
        now += 400; s.mark("facebook")
        assertNull(s.slowStartContext(500))
    }

    @Test
    fun aSlowStartNamesTheSlowestStepAndTheTimes() {
        val s = steps()
        now += 300; s.mark("hilt")
        now += 5; s.mark("reporter")
        now += 1_900; s.mark("facebook")
        now += 600; s.mark("enjoy")
        val ctx = s.slowStartContext(450)!!
        assertEquals("main", ctx["thread"])
        assertEquals("facebook", ctx["step"])
        assertEquals("1900", ctx["step_ms"])
        assertEquals("2805", ctx["total_ms"])
        assertEquals("450", ctx["pre_ms"])
        assertEquals("steps under the floor are left out, slowest first", "facebook=1900,enjoy=600,hilt=300", ctx["steps"])
    }

    @Test
    fun timeBeforeOnCreateIsInformationOnly() {
        val s = steps()
        now += 900; s.mark("hilt")
        assertNull("a stale process start time must not make a fast onCreate look slow", s.slowStartContext(60_000))
        now += 1_500; s.mark("tiktok")
        assertFalse("an impossible process start time is left out", s.slowStartContext(10_000_000)!!.containsKey("pre_ms"))
        assertNull("one report per launch", s.slowStartContext(null))
        val unknown = steps()
        now += 2_400; unknown.mark("hilt")
        assertFalse(unknown.slowStartContext(null)!!.containsKey("pre_ms"))
    }

    @Test
    fun theSummaryKeepsAtMostEightSteps() {
        val s = steps()
        StartupSteps.NAMES.forEach { now += 300; s.mark(it) }
        assertEquals(StartupSteps.MAX_STEPS, s.stepsSummary().split(',').size)
        assertTrue(StartupSteps.isSummary(s.stepsSummary()))
    }

    @Test
    fun theReportCarriesTheStartupContextThroughTheSanitizer() {
        val s = steps()
        now += 2_500; s.mark("hilt")
        now += 100; s.mark("firebase")
        val body = JSONObject(ReportPayload.build("failure", "1.15.33", ReportFlow.APP_START, null, ReportReason.SLOW_START,
            s.slowStartContext(800)!!, TEST_DEVICE))
        val ctx = body.getJSONObject("context")
        assertEquals("hilt", ctx.getString("step"))
        assertEquals("2500", ctx.getString("step_ms"))
        assertEquals("2600", ctx.getString("total_ms"))
        assertEquals("800", ctx.getString("pre_ms"))
        assertEquals("hilt=2500,firebase=100", ctx.getString("steps"))
        assertEquals("main", ctx.getString("thread"))
        assertTrue(body.toString().contains("app.start"))
    }

    @Test
    fun theWatchdogNamesTheStepTheMainThreadIsStuckIn() {
        val s = steps()
        now += 300; s.mark("hilt")
        now += 10; s.mark("reporter")
        now += 100; s.mark("firebase")
        now += 1_000
        assertNull("not yet slow", s.watchdogContext(null))
        now += 1_000
        val ctx = s.watchdogContext(400)!!
        assertEquals("the step after the last finished one", "funnel", ctx["step"])
        assertEquals("2000", ctx["step_ms"])
        assertEquals("2410", ctx["total_ms"])
        assertEquals("1", ctx["stuck"])
        assertEquals("400", ctx["pre_ms"])
        assertEquals("hilt=300,firebase=100", ctx["steps"])
        assertEquals("sanitizer keeps every key", ctx, FailureSanitizer.context(ctx))
        // The launch is reported once: not again by the watchdog, nor at the end of onCreate.
        assertNull(s.watchdogContext(400))
        now += 500; s.mark("funnel"); s.finish()
        assertNull(s.slowStartContext(400))
    }

    @Test
    fun theWatchdogStaysQuietOnceOnCreateHasReturned() {
        val s = steps()
        now += 2_500; s.mark("hilt"); s.finish()
        now += 1_000
        assertNull(s.watchdogContext(null))
        assertEquals("the end-of-onCreate report covers it", "hilt", s.slowStartContext(null)!!["step"])
    }

    @Test
    fun aStuckFirstStepIsNamed() {
        val s = steps()
        now += 3_000
        assertEquals("hilt", s.watchdogContext(null)!!["step"])
    }

    @Test
    fun theSanitizerDropsUnknownStepNamesAndFreeText() {
        val ctx = FailureSanitizer.context(mapOf(
            "step" to "Recording_2026-01-02.m4a",
            "steps" to "hilt=10,secret_notes=900",
            "step_ms" to "slow",
            "total_ms" to "2600",
        ))
        assertEquals(mapOf("total_ms" to "2600"), ctx)
        assertTrue(StartupSteps.isSummary(""))
        assertFalse(StartupSteps.isSummary("hilt=10;facebook=20"))
    }
}
