package com.kreativekoala.echonote.lifecycle

import com.kreativekoala.echonote.diagnostics.ReportFlow
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LifecycleRecorderTest {
    private val day = MS_PER_DAY
    private var n = 0
    private fun recorder(store: LifecycleStore = InMemoryLifecycleStore()) = LifecycleRecorder(store) { "00000000-0000-4000-8000-00000000000${++n}" }

    @Test fun sessionsAreCountedAndTheGapIsReturned() {
        val r = recorder()
        assertNull(r.onSessionStart(10 * day))
        assertEquals(0L, r.onSessionStart(10 * day + 5))
        assertEquals(16L, r.onSessionStart(26 * day))
        assertEquals(3, r.snapshot().sessions)
        assertEquals(10L, r.snapshot().firstDay)
    }

    @Test fun onlyListedScreensAndErrorsAreRemembered() {
        val r = recorder()
        r.onScreen("recordings"); assertEquals("recordings", r.snapshot().lastScreen)
        r.onScreen("player/abc123"); assertEquals("route arguments and unknown routes are dropped", "recordings", r.snapshot().lastScreen)
        r.onScreen("playback?x=1".replace("playback?x=1", "settings?tab=2")); assertEquals("settings", r.snapshot().lastScreen)
        r.onScreen("My secret meeting"); assertEquals("settings", r.snapshot().lastScreen)
        r.onError("tx_run"); assertEquals("tx_run", r.snapshot().lastError)
        r.onError("java.io.IOException: /sdcard/Recordings/secret.m4a"); assertEquals("tx_run", r.snapshot().lastError)
        r.onError(null); assertEquals("tx_run", r.snapshot().lastError)
    }

    @Test fun everyFailureFlowHasAShortFixedCode() {
        val codes = ReportFlow.entries.map { LifecycleVocabulary.errorOf(it) }
        assertEquals("one code per flow", codes.size, codes.toSet().size)
        val re = Regex("^[a-z0-9_]{1,32}$")
        for (c in codes + LifecycleVocabulary.ERROR_RECOVERED) assertTrue(c, re.matches(c))
        assertEquals(ReportFlow.entries.size + 1, LifecycleVocabulary.ERRORS.size)
        for (s in LifecycleVocabulary.SCREENS) assertTrue(s, re.matches(s))
    }

    @Test fun oneHeartbeatPerUtcDayAndBackOffAfterFailures() {
        val r = recorder()
        assertFalse("no id yet", r.heartbeatDue(5 * day))
        r.onSessionStart(5 * day)
        assertTrue(r.heartbeatDue(5 * day + 1))
        r.markHeartbeatSent(5 * day + 1)
        assertFalse(r.heartbeatDue(5 * day + 1000))
        assertFalse(r.heartbeatDue(5 * day + day - 1))
        assertTrue(r.heartbeatDue(6 * day))
        r.markHeartbeatFailed(6 * day)
        assertFalse("6 h back-off", r.heartbeatDue(6 * day + 5 * 3_600_000L))
        assertTrue(r.heartbeatDue(6 * day + 6 * 3_600_000L))
        r.markHeartbeatFailed(6 * day + 6 * 3_600_000L)
        assertEquals(2, r.snapshot().failures)
        assertFalse(r.heartbeatDue(6 * day + 17 * 3_600_000L))
        assertTrue(r.heartbeatDue(6 * day + 19 * 3_600_000L))
        r.markHeartbeatFailed(100 * day); r.markHeartbeatFailed(100 * day)
        assertEquals("the wait never exceeds a day", 100 * day + 24 * 3_600_000L, r.snapshot().retryNotBeforeMs)
    }

    @Test fun stateSurvivesARestartAndWipeForgetsEverything() {
        val dir = kotlin.io.path.createTempDirectory("lifecycle-test").toFile()
        val file = File(dir, "state.json")
        val r1 = recorder(FileLifecycleStore(file))
        r1.onSessionStart(3 * day); r1.onScreen("folders"); r1.onError("model_dl")
        r1.updatePrompts { RiskPromptPolicy.afterShown(it, PromptKind.SAVE_FAILED, 3) }
        val id = r1.installId()
        val r2 = LifecycleRecorder(FileLifecycleStore(file))
        assertEquals(id, r2.installId())
        assertEquals("folders", r2.snapshot().lastScreen)
        assertEquals("model_dl", r2.snapshot().lastError)
        assertEquals(1, r2.prompts().perTrigger["save_failed"])
        r2.wipe()
        assertFalse(file.exists())
        assertEquals("", r2.snapshot().installId)
        assertEquals(PromptLimits(), r2.prompts())
        dir.deleteRecursively()
    }

    @Test fun aCorruptFileStartsFreshInsteadOfCrashing() {
        val dir = kotlin.io.path.createTempDirectory("lifecycle-test").toFile()
        val file = File(dir, "state.json"); file.writeText("{not json")
        assertEquals(LifecycleState(), FileLifecycleStore(file).load())
        dir.deleteRecursively()
    }

    @Test fun aFileEditedToHoldFreeTextCannotSmuggleItIntoTheHeartbeat() {
        val s = LifecycleState(installId = "x", lastScreen = "secret title", lastError = "c:/users/me").toJson()
        val back = LifecycleState.fromJson(s)!!
        assertNull(back.lastScreen); assertNull(back.lastError)
    }
}
