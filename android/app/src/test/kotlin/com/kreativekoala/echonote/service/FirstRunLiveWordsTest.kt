package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.lifecycle.InstallSteps
import com.kreativekoala.echonote.lifecycle.PromptKind
import com.kreativekoala.echonote.lifecycle.RiskPromptPayload
import com.kreativekoala.echonote.modeldl.DownloadErrorCode
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 2026-12-29: first-session live words. The Fast model downloads before it is needed (with retries), live words wait for it
 * and switch to it in the same recording, an engine that hears speech but gives no words is reported, and outcome steps carry
 * the install id.
 */
class FirstRunLiveWordsTest {
    private val en = TranscriptionLanguage.ENGLISH

    private class Harness(failures: List<Throwable?>) {
        var onDisk = false
        val queue = ArrayDeque(failures)
        var attempts = 0
        val sleeps = mutableListOf<Long>()
        val reported = mutableListOf<Throwable>()
        val results = mutableListOf<Boolean>()
        val pending = mutableListOf<Runnable>()
        val core = FastModelPrefetchCore(
            isOnDisk = { onDisk },
            attempt = {
                attempts++
                val f = if (queue.isEmpty()) null else queue.removeFirst()
                if (f != null) throw f
                onDisk = true
            },
            onFinalFailure = { _, e -> reported += e },
            runInBackground = { pending += it },
            sleep = { sleeps += it },
            retryDelaysMs = listOf(30_000L, 120_000L),
        ).also { c -> c.addListener { _, ok -> results += ok } }

        fun runAll() { while (pending.isNotEmpty()) pending.removeAt(0).run() }
    }

    @Test fun downloadsOnceWhileRunningAndReportsReady() {
        val h = Harness(emptyList())
        assertEquals(FastModelPrefetchCore.State.RUNNING, h.core.request(en))
        assertEquals(FastModelPrefetchCore.State.RUNNING, h.core.request(en)) // a second request joins the first
        assertEquals(1, h.pending.size)
        h.runAll()
        assertEquals(1, h.attempts)
        assertEquals(listOf(true), h.results)
        assertEquals(FastModelPrefetchCore.State.READY, h.core.state(en))
        assertEquals(FastModelPrefetchCore.State.READY, h.core.request(en))
        assertTrue(h.reported.isEmpty())
    }

    @Test fun networkTroubleIsRetriedWithBackoffThenSucceeds() {
        val h = Harness(listOf(ModelDownloadException(DownloadErrorCode.RETRIES_EXHAUSTED), IOException("reset")))
        h.core.request(en); h.runAll()
        assertEquals(3, h.attempts)
        assertEquals(listOf(30_000L, 120_000L), h.sleeps)
        assertEquals(listOf(true), h.results)
        assertTrue("a retry that worked is not a failure", h.reported.isEmpty())
    }

    @Test fun finalFailureIsReportedOnceAndAFailedLanguageCanBeRequestedAgain() {
        val e = ModelDownloadException(DownloadErrorCode.TIMEOUT)
        val h = Harness(listOf(e, e, e))
        h.core.request(en); h.runAll()
        assertEquals(3, h.attempts)
        assertEquals(listOf(e), h.reported)
        assertEquals(listOf(false), h.results)
        assertEquals(FastModelPrefetchCore.State.FAILED, h.core.state(en))
        // The next recording start retries (the .part file is resumed by the downloader).
        assertEquals(FastModelPrefetchCore.State.RUNNING, h.core.request(en)); h.runAll()
        assertEquals(listOf(false, true), h.results)
    }

    @Test fun permanentFailuresAreNotRetried() {
        val e = ModelDownloadException(DownloadErrorCode.NO_SPACE)
        val h = Harness(listOf(e))
        h.core.request(en); h.runAll()
        assertEquals(1, h.attempts)
        assertTrue(h.sleeps.isEmpty())
        assertEquals(listOf(e), h.reported)
    }

    @Test fun retryableClassification() {
        assertTrue(FastModelPrefetchCore.isRetryable(ModelDownloadException(DownloadErrorCode.OFFLINE)))
        assertTrue(FastModelPrefetchCore.isRetryable(ModelDownloadException(DownloadErrorCode.HTTP_STATUS, httpStatus = 503)))
        assertTrue(FastModelPrefetchCore.isRetryable(ModelDownloadException(DownloadErrorCode.HTTP_STATUS, httpStatus = 429)))
        assertFalse(FastModelPrefetchCore.isRetryable(ModelDownloadException(DownloadErrorCode.HTTP_STATUS, httpStatus = 404)))
        assertFalse(FastModelPrefetchCore.isRetryable(ModelDownloadException(DownloadErrorCode.HASH_MISMATCH)))
        assertFalse(FastModelPrefetchCore.isRetryable(IllegalStateException("x")))
    }

    @Test fun languagesWithoutAFastModelAreNeverRequested() {
        val noVosk = TranscriptionLanguage.values().firstOrNull { !it.hasVosk } ?: return
        val h = Harness(emptyList())
        assertEquals(FastModelPrefetchCore.State.IDLE, h.core.request(noVosk))
        assertTrue(h.pending.isEmpty())
    }

    @Test fun launchPrefetchRule() {
        fun go(fast: Boolean, live: Boolean, unmetered: Boolean, onDisk: Boolean = false, hasVosk: Boolean = true) =
            FastModelPrefetchCore.shouldPrefetchAtLaunch(hasVosk, onDisk, fast, live, unmetered)
        assertTrue("first transcription downloads it anyway", go(fast = true, live = false, unmetered = false))
        assertTrue(go(fast = false, live = true, unmetered = true))
        assertFalse("live words alone never spend mobile data at launch", go(fast = false, live = true, unmetered = false))
        assertFalse(go(fast = true, live = true, unmetered = true, onDisk = true))
        assertFalse(go(fast = true, live = true, unmetered = true, hasVosk = false))
    }

    @Test fun engineChoiceWaitsForTheDownloadInsteadOfShowingNothing() {
        assertEquals(LivePlan.Choice.VOSK, LivePlan.choose(modelOnDisk = true, onDeviceAvailable = true, modelDownloading = false))
        assertEquals(LivePlan.Choice.ON_DEVICE, LivePlan.choose(modelOnDisk = false, onDeviceAvailable = true, modelDownloading = true))
        assertEquals(LivePlan.Choice.WAIT_FOR_MODEL, LivePlan.choose(modelOnDisk = false, onDeviceAvailable = false, modelDownloading = true))
        assertEquals(LivePlan.Choice.NONE, LivePlan.choose(modelOnDisk = false, onDeviceAvailable = false, modelDownloading = false))
    }

    @Test fun modelArrivalSwitchesToVoskUnlessWordsAreAlreadyShowing() {
        assertEquals(LivePlan.ModelDecision.SWITCH_TO_VOSK, LivePlan.onModel(ok = true, voskRunning = false, wordsShown = false, waiting = true))
        assertEquals(LivePlan.ModelDecision.SWITCH_TO_VOSK, LivePlan.onModel(ok = true, voskRunning = false, wordsShown = false, waiting = false))
        assertEquals(LivePlan.ModelDecision.KEEP, LivePlan.onModel(ok = true, voskRunning = false, wordsShown = true, waiting = false))
        assertEquals(LivePlan.ModelDecision.KEEP, LivePlan.onModel(ok = true, voskRunning = true, wordsShown = false, waiting = false))
        assertEquals(LivePlan.ModelDecision.GIVE_UP, LivePlan.onModel(ok = false, voskRunning = false, wordsShown = false, waiting = true))
        assertEquals(LivePlan.ModelDecision.KEEP, LivePlan.onModel(ok = false, voskRunning = false, wordsShown = false, waiting = false))
    }

    private fun tone(ms: Int, amplitude: Int): ByteArray {
        val b = ByteArray(ms * 32)
        var i = 0
        while (i < b.size) {
            val v = if ((i / 2) % 2 == 0) amplitude else -amplitude
            b[i] = (v and 0xff).toByte(); b[i + 1] = ((v shr 8) and 0xff).toByte(); i += 2
        }
        return b
    }

    @Test fun noWordsWatchFiresOnceAfterTwelveSecondsOfSpeechWithoutText() {
        val w = NoWordsWatch()
        val loud = tone(100, 8000) // about -12 dBFS
        var fired = 0
        repeat(119) { if (w.onChunk(loud, loud.size, "")) fired++ }
        assertEquals(0, fired)
        repeat(20) { if (w.onChunk(loud, loud.size, "")) fired++ }
        assertEquals(1, fired)
    }

    @Test fun noWordsWatchIgnoresSilenceAndIsDisarmedByText() {
        val quiet = tone(100, 10) // about -70 dBFS
        val w = NoWordsWatch()
        repeat(300) { assertFalse(w.onChunk(quiet, quiet.size, "")) }
        val loud = tone(100, 8000)
        val w2 = NoWordsWatch()
        assertFalse(w2.onChunk(loud, loud.size, "hello"))
        repeat(300) { assertFalse(w2.onChunk(loud, loud.size, "")) }
        assertEquals(-120.0, NoWordsWatch.dbfs(ByteArray(64), 64), 0.0)
    }

    @Test fun watchedRecognizerPassesThroughAndCallsStallOnce() {
        var stalls = 0
        val inner = object : LiveRecognizer {
            var closed = false
            override fun accept(buf: ByteArray, len: Int) = LiveHypothesis("", false)
            override fun close() { closed = true }
        }
        val r = WatchedRecognizer(inner, NoWordsWatch(loudMsLimit = 200)) { stalls++ }
        val loud = tone(100, 8000)
        repeat(10) { assertEquals(LiveHypothesis("", false), r.accept(loud, loud.size)) }
        assertEquals(1, stalls)
        r.close(); assertTrue(inner.closed)
    }

    @Test fun newLiveReasonsAreAllowedLabels() {
        for (r in listOf("no_words", "model_not_ready", "model_download_failed")) assertTrue(r, r in FunnelTracker.LIVE_REASONS)
    }

    @Test fun installStepNamesAreShortFixedCodes() {
        assertEquals("ls_ondevice", InstallSteps.name("ls_", "ondevice"))
        assertEquals("lu_language_not_installe", InstallSteps.name("lu_", "language_not_installed")) // cut to the server's 24
        assertTrue(InstallSteps.name("lu_", "no_model_no_recognizer")!!.length <= 24)
        assertEquals("pr_model_download_failed", InstallSteps.name("pr_", "model_download_failed"))
        assertEquals("mdf_retries_exhausted", InstallSteps.name("mdf_", "retries_exhausted"))
        assertEquals("lf_free_text_", InstallSteps.name("lf_", "Free Text!"))
        for (s in listOf("ls_vosk", "mds_vosk", "lnw_ondevice")) assertTrue(Regex("^[a-z0-9_]{1,24}$").matches(InstallSteps.name("", s)!!))
    }

    @Test fun installStepBodyCarriesOnlyTheFixedKeys() {
        val body = InstallSteps.body("bc7e416b-c001-4704-b5f2-cb2153cd8c42", "lu_language_not_install", "1.15.31")!!
        val o = JSONObject(body)
        assertEquals(InstallSteps.KEYS, o.keys().asSequence().toSet())
        assertEquals("step", o.getString("ev"))
        assertEquals("clearvoice", o.getString("app"))
        assertNull(InstallSteps.body("", "ls_vosk", "1"))
        assertNull(InstallSteps.body("id", "Bad Step", "1"))
    }

    @Test fun questionCountersAreTaggedForRobots() {
        val robot = JSONObject(RiskPromptPayload.event(PromptKind.MODEL_DOWNLOAD_FAILED, "shown") { "$it.robot" })
        assertEquals("model_download_failed.robot", robot.getString("trigger"))
        val person = JSONObject(RiskPromptPayload.event(PromptKind.MODEL_DOWNLOAD_FAILED, "shown"))
        assertEquals("model_download_failed", person.getString("trigger"))
        // A tag the server would refuse falls back to the plain trigger instead of losing the counter.
        val bad = JSONObject(RiskPromptPayload.event(PromptKind.MODEL_DOWNLOAD_FAILED, "shown") { "$it robot!" })
        assertEquals("model_download_failed", bad.getString("trigger"))
    }
}
