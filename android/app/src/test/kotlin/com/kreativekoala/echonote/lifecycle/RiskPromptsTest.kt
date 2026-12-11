package com.kreativekoala.echonote.lifecycle

import com.kreativekoala.echonote.diagnostics.ReportFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RiskPromptsTest {
    private val day = MS_PER_DAY
    private fun controller(): Pair<RiskPromptController, LifecycleRecorder> {
        val r = LifecycleRecorder(InMemoryLifecycleStore()) { "2f1c6d3e-9c1b-4c55-8a4e-0d2f6a1b7c90" }
        r.onSessionStart(100 * day); r.onScreen("playback"); r.onError("tx_run")
        return RiskPromptController(r) to r
    }

    @Test fun onlyRealLossesQueueAQuestion() {
        val asked = ReportFlow.entries.filter { PromptKind.forFlow(it) != null }.toSet()
        assertEquals(
            setOf(ReportFlow.TRANSCRIPTION_RUN, ReportFlow.MODEL_DOWNLOAD, ReportFlow.MODEL_VERIFY, ReportFlow.RECORDING_STOP, ReportFlow.RECORDING_WRITE),
            asked
        )
        assertEquals(PromptKind.TRANSCRIPTION_FAILED, PromptKind.forFlow(ReportFlow.TRANSCRIPTION_RUN))
        assertEquals(PromptKind.MODEL_DOWNLOAD_FAILED, PromptKind.forFlow(ReportFlow.MODEL_VERIFY))
        assertEquals(PromptKind.SAVE_FAILED, PromptKind.forFlow(ReportFlow.RECORDING_WRITE))
        assertNull("a crash or a billing check is not a question moment", PromptKind.forFlow(ReportFlow.CRASH))
        assertNull(PromptKind.forFlow(ReportFlow.TRANSCRIPTION_LIVE))
    }

    @Test fun idsMatchWhatTheServerAccepts() {
        val id = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,47}$")
        val families = setOf("pulse", "friction", "intent", "return", "exit", "uninstall_page")
        for (k in PromptKind.entries) {
            assertTrue(k.trigger, id.matches(k.trigger)); assertTrue(k.family, k.family in families)
            assertTrue(k.chips.size in 1..5)
            for (c in k.chips) assertTrue(c, id.matches(c))
        }
        assertEquals("the app declares one trigger id per moment", PromptKind.entries.size, PromptKind.entries.map { it.trigger }.toSet().size)
    }

    @Test fun theAnswerBodyHasTheShapeTheServerReads() {
        val (c, _) = controller()
        assertTrue(c.request(PromptKind.TRANSCRIPTION_FAILED, 100 * day))
        val req = c.pending.value!!
        val bodies = c.answer(req, "too_slow", "  it hangs at 90%  ", 100 * day, "1.15.11", 34, "en")
        assertEquals(2, bodies.size)
        val a = JSONObject(bodies[0])
        assertEquals("clearvoice", a.getString("app")); assertEquals("answer", a.getString("type"))
        assertEquals("friction", a.getString("form")); assertEquals("transcription_failed", a.getString("trigger"))
        assertEquals("2f1c6d3e-9c1b-4c55-8a4e-0d2f6a1b7c90", a.getString("sig_id"))
        assertEquals("too_slow", a.getJSONArray("answer").getString(0)); assertEquals(1, a.getJSONArray("answer").length())
        assertEquals("it hangs at 90%", a.getString("note"))
        assertEquals("playback", a.getJSONObject("ctx").getString("screen")); assertEquals("tx_run", a.getJSONObject("ctx").getString("error"))
        val e = JSONObject(bodies[1])
        assertEquals("event", e.getString("type")); assertEquals("answered", e.getString("event")); assertEquals(1, e.getInt("n"))
        assertFalse("counters carry no id and no text", e.has("sig_id") || e.has("note"))
        assertNull(c.pending.value)
    }

    @Test fun aChipOutsideTheListAndALongNoteAreHandledSafely() {
        val (c, _) = controller()
        c.request(PromptKind.SAVE_FAILED, 100 * day)
        val req = c.pending.value!!
        assertTrue(c.answer(req, "<script>", null, 100 * day, "1", 34, "en").isEmpty())
        assertEquals(500, RiskPromptPayload.cleanNote("x".repeat(900))!!.length)
        assertNull(RiskPromptPayload.cleanNote("   ")); assertNull(RiskPromptPayload.cleanNote(null))
    }

    @Test fun oneQuestionPerSessionAndPerWeek() {
        val (c, r) = controller()
        assertTrue(c.request(PromptKind.TRANSCRIPTION_FAILED, 100 * day))
        val first = c.pending.value!!
        assertFalse("one waiting at a time", c.request(PromptKind.SAVE_FAILED, 100 * day + 1000))
        assertEquals("shown", JSONObject(c.shown(first, 100 * day + 2000)!!).getString("event"))
        c.dismiss(first, 100 * day + 3000)
        assertFalse("not twice in one session", c.request(PromptKind.SAVE_FAILED, 100 * day + 4000))
        // a new session (new controller over the same stored state)
        val c2 = RiskPromptController(r)
        assertFalse("a month of quiet after Not now", c2.request(PromptKind.SAVE_FAILED, 105 * day))
        assertFalse(c2.request(PromptKind.SAVE_FAILED, 129 * day))
        assertTrue(c2.request(PromptKind.SAVE_FAILED, 130 * day))
    }

    @Test fun neverMeansNever() {
        val (c, r) = controller()
        c.request(PromptKind.SAVE_FAILED, 100 * day)
        val req = c.pending.value!!
        c.shown(req, 100 * day); c.never(req)
        val later = RiskPromptController(r)
        for (d in listOf(110L, 500L, 5000L)) for (k in PromptKind.entries) assertFalse(later.request(k, d * day))
    }

    @Test fun limitsCapTheLifetimeAndEachMoment() {
        var l = PromptLimits()
        assertTrue(RiskPromptPolicy.allowed(l, PromptKind.SAVE_FAILED, 10))
        l = RiskPromptPolicy.afterShown(l, PromptKind.SAVE_FAILED, 10)
        assertFalse("within 7 days", RiskPromptPolicy.allowed(l, PromptKind.TRANSCRIPTION_FAILED, 16))
        assertTrue(RiskPromptPolicy.allowed(l, PromptKind.TRANSCRIPTION_FAILED, 17))
        l = RiskPromptPolicy.afterShown(l, PromptKind.SAVE_FAILED, 20)
        assertFalse("each moment at most twice", RiskPromptPolicy.allowed(l, PromptKind.SAVE_FAILED, 40))
        l = RiskPromptPolicy.afterShown(l, PromptKind.RETURN_AFTER_ABSENCE, 40)
        assertFalse("the welcome-back question only once", RiskPromptPolicy.allowed(l, PromptKind.RETURN_AFTER_ABSENCE, 90))
        l = RiskPromptPolicy.afterShown(l, PromptKind.MODEL_DOWNLOAD_FAILED, 60)
        assertEquals(4, l.shownTotal)
        for (k in PromptKind.entries) assertFalse("4 in a lifetime", RiskPromptPolicy.allowed(l, k, 1000))
        assertEquals(70L, RiskPromptPolicy.afterAnswer(PromptLimits(), 10).snoozeUntilDay)
    }

    @Test fun aFailureQuestionThatWaitedTooLongIsDropped() {
        val (c, _) = controller()
        c.request(PromptKind.TRANSCRIPTION_FAILED, 100 * day)
        val req = c.pending.value!!
        val late = 100 * day + RiskPromptPolicy.PENDING_TTL_MS + 1
        assertFalse(c.showable(req, late))
        assertNull(c.shown(req, late))
        assertNull(c.pending.value)
        assertTrue("and nothing was counted against the person", c.request(PromptKind.TRANSCRIPTION_FAILED, late))
    }

    @Test fun theWelcomeBackQuestionThresholdIsFourteenDays() {
        assertEquals(14L, RiskPromptPolicy.RETURN_AFTER_DAYS)
        assertTrue(PromptKind.RETURN_AFTER_ABSENCE.isReturn)
        assertFalse(PromptKind.SAVE_FAILED.isReturn)
    }
}
