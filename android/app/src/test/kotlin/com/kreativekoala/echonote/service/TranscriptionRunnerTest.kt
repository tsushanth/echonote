package com.kreativekoala.echonote.service

import android.content.Context
import android.content.SharedPreferences
import com.kreativekoala.echonote.data.model.Recording
import com.kreativekoala.echonote.data.model.TranscriptionEngine
import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.data.repository.RecordingRepository
import com.kreativekoala.echonote.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The run lives outside any screen: it saves its own result, queues a second request, and a run cut short by process death is
 * started once more at the next launch (never in a loop).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionRunnerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val prefsData = HashMap<String, Any?>()
    private val rows = HashMap<String, Recording>()
    private val service = mockk<TranscriptionService>(relaxed = true)
    private val repo = mockk<RecordingRepository>()
    private val settings = mockk<SettingsRepository>()
    private lateinit var context: Context

    private fun fakePrefs(): SharedPreferences {
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putString(any(), any()) } answers { prefsData[firstArg()] = secondArg<String?>(); editor }
        every { editor.putStringSet(any(), any()) } answers { prefsData[firstArg()] = secondArg<Set<String>?>(); editor }
        every { editor.commit() } returns true
        every { editor.apply() } returns Unit
        val prefs = mockk<SharedPreferences>()
        every { prefs.getString(any(), any()) } answers { prefsData[firstArg()] as String? ?: secondArg() }
        @Suppress("UNCHECKED_CAST")
        every { prefs.getStringSet(any(), any()) } answers { (prefsData[firstArg()] as Set<String>? ?: secondArg<Set<String>?>())?.toMutableSet() }
        every { prefs.edit() } returns editor
        return prefs
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val prefs = fakePrefs()
        context = mockk(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.applicationContext } returns context
        coEvery { repo.getRecordingById(any()) } answers { rows[firstArg()] }
        coEvery { repo.updateRecording(any()) } answers { val r = firstArg<Recording>(); rows[r.id] = r }
        every { settings.transcriptionLanguage } returns flowOf(TranscriptionLanguage.ENGLISH)
        every { settings.contributeVoiceData } returns flowOf(false)
        every { settings.autoCopyTranscript } returns flowOf(false)
        every { settings.autoDeleteAudioAfterTranscription } returns flowOf(false)
        coEvery { service.effectiveEngine(any()) } returns TranscriptionEngine.FAST
        coEvery { service.otherEngine(TranscriptionEngine.FAST) } returns TranscriptionEngine.ACCURATE
        coEvery { service.otherEngine(TranscriptionEngine.ACCURATE) } returns TranscriptionEngine.FAST
        coEvery { service.languageKey() } returns "ENGLISH"
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    private fun recording(id: String): Recording {
        val f = tmp.newFile("$id.m4a")
        return Recording(id = id, title = "t-$id", fileUri = f.absolutePath).also { rows[id] = it }
    }

    private var successes = 0
    private var errors = 0

    private fun runner() = TranscriptionRunner(context, service, repo, settings).also {
        it.recordSuccess = { successes++ }
        it.reportError = { errors++ }
        it.notify = false
    }

    @Test fun savesTheTranscriptItselfAndKeepsARenameMadeDuringTheRun() = runTest {
        val rec = recording("a")
        val gate = CompletableDeferred<Unit>()
        coEvery { service.transcribe(rec.fileUri, false, any()) } coAnswers { gate.await(); TranscriptionResult.Success("hello there") }
        val r = runner()
        val outcomes = mutableListOf<TranscriptionRunner.Outcome>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { r.outcomes.collect { outcomes += it } }

        r.start("a")
        assertEquals("a", r.runningId.value)
        rows["a"] = rows["a"]!!.copy(title = "Renamed") // the person renames it while it runs
        gate.complete(Unit)

        assertEquals("hello there", rows["a"]!!.transcript)
        assertEquals("Renamed", rows["a"]!!.title)
        assertNull(r.runningId.value)
        val done = outcomes.single() as TranscriptionRunner.Outcome.Done
        assertEquals("a", done.recordingId)
        assertEquals("hello there", done.text)
        assertEquals(1, successes)
    }

    @Test fun aFailureIsPassedOnWithTheQuietFlagAndSavesNothing() = runTest {
        recording("q")
        coEvery { service.transcribe(any(), any(), any()) } returns TranscriptionResult.Error("very quiet", quiet = true)
        val r = runner()
        val outcomes = mutableListOf<TranscriptionRunner.Outcome>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { r.outcomes.collect { outcomes += it } }

        r.start("q")

        val failed = outcomes.single() as TranscriptionRunner.Outcome.Failed
        assertTrue(failed.quiet)
        assertEquals(1, errors)
        assertEquals(0, successes)
        assertNull(rows["q"]!!.transcript)
        coVerify(exactly = 0) { repo.updateRecording(any()) }
    }

    @Test fun aSecondRequestWaitsForTheFirstAndADuplicateIsIgnored() = runTest {
        val a = recording("a"); val b = recording("b")
        val gate = CompletableDeferred<Unit>()
        coEvery { service.transcribe(a.fileUri, any(), any()) } coAnswers { gate.await(); TranscriptionResult.Success("A") }
        coEvery { service.transcribe(b.fileUri, any(), any()) } returns TranscriptionResult.Success("B")
        val r = runner()

        r.start("a"); r.start("b"); r.start("b"); r.start("a")
        assertEquals("a", r.runningId.value)
        assertTrue(r.isQueued("b"))
        gate.complete(Unit)

        assertEquals("A", rows["a"]!!.transcript)
        assertEquals("B", rows["b"]!!.transcript)
        coVerify(exactly = 1) { service.transcribe(b.fileUri, any(), any()) }
        assertFalse(r.isQueued("b"))
    }

    @Test fun aRunCutShortByProcessDeathIsStartedOnceAtTheNextLaunch() = runTest {
        val rec = recording("k")
        coEvery { service.transcribe(rec.fileUri, any(), any()) } coAnswers { CompletableDeferred<Unit>().await(); error("unreachable") }
        runner().start("k") // the process dies here: the run never ends

        coEvery { service.transcribe(rec.fileUri, any(), any()) } returns TranscriptionResult.Success("back")
        runner().resumeInterrupted() // next launch
        assertEquals("back", rows["k"]!!.transcript)

        // and a run that kills the process every time is not started on every launch
        rows["k"] = rows["k"]!!.copy(transcript = null)
        coEvery { service.transcribe(rec.fileUri, any(), any()) } coAnswers { CompletableDeferred<Unit>().await(); error("unreachable") }
        runner().start("k")
        runner().resumeInterrupted()
        coVerify(exactly = 3) { service.transcribe(rec.fileUri, any(), any()) } // start, resume, start, and no second resume
    }

    @Test fun reopeningTheAppWhileTheRunGoesOnDoesNotCountAsAnInterruption() = runTest {
        val rec = recording("live")
        val gate = CompletableDeferred<Unit>()
        coEvery { service.transcribe(rec.fileUri, any(), any()) } coAnswers { gate.await(); TranscriptionResult.Success("ok") }
        val r = runner()
        r.start("live")
        r.resumeInterrupted() // activity recreated in the same process
        gate.complete(Unit)
        coVerify(exactly = 1) { service.transcribe(rec.fileUri, any(), any()) }
        assertEquals("ok", rows["live"]!!.transcript)
    }

    @Test fun nothingIsResumedForARecordingThatAlreadyHasText() = runTest {
        val rec = recording("t")
        coEvery { service.transcribe(rec.fileUri, any(), any()) } coAnswers { CompletableDeferred<Unit>().await(); error("unreachable") }
        runner().start("t")
        rows["t"] = rows["t"]!!.copy(transcript = "typed by hand")
        runner().resumeInterrupted()
        coVerify(exactly = 1) { service.transcribe(rec.fileUri, any(), any()) }
    }
}


/** The same failing file is not re-run without end (one person ran one file 38 times on 1.15.17-1.15.25). */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionRepeatTest {
    @get:Rule val tmp = TemporaryFolder()
    private val prefsData = HashMap<String, Any?>()
    private val rows = HashMap<String, Recording>()
    private val service = mockk<TranscriptionService>(relaxed = true)
    private val repo = mockk<RecordingRepository>()
    private val settings = mockk<SettingsRepository>()
    private lateinit var context: Context
    private val engines = mutableListOf<TranscriptionEngine?>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putString(any(), any()) } answers { prefsData[firstArg()] = secondArg<String?>(); editor }
        every { editor.commit() } returns true
        val prefs = mockk<SharedPreferences>()
        every { prefs.getString(any(), any()) } answers { prefsData[firstArg()] as String? ?: secondArg() }
        every { prefs.edit() } returns editor
        context = mockk(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.getString(any()) } returns "No speech detected in this recording"
        coEvery { repo.getRecordingById(any()) } answers { rows[firstArg()] }
        coEvery { service.effectiveEngine(any()) } answers { firstArg<TranscriptionEngine?>() ?: TranscriptionEngine.FAST }
        coEvery { service.otherEngine(TranscriptionEngine.FAST) } returns TranscriptionEngine.ACCURATE
        coEvery { service.otherEngine(TranscriptionEngine.ACCURATE) } returns TranscriptionEngine.FAST
        coEvery { service.languageKey() } returns "ENGLISH"
        coEvery { service.transcribe(any(), any(), any()) } answers {
            engines += thirdArg<TranscriptionEngine?>()
            TranscriptionResult.Error("No speech detected in this recording", code = "no_speech", content = true)
        }
        val f = tmp.newFile("r.m4a")
        rows["r"] = Recording(id = "r", title = "t", fileUri = f.absolutePath)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    private fun runner() = TranscriptionRunner(context, service, repo, settings).also {
        it.recordSuccess = {}
        it.reportError = {}
        it.notify = false
    }

    @Test fun afterTwoFailuresTheOtherEngineIsOfferedAndUsedThenRunsStop() = runTest {
        val r = runner()
        val outcomes = mutableListOf<TranscriptionRunner.Outcome.Failed>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { r.outcomes.collect { outcomes += it as TranscriptionRunner.Outcome.Failed } }

        r.start("r"); r.start("r")
        assertEquals(listOf(TranscriptionEngine.FAST, TranscriptionEngine.FAST), engines)
        assertNull(outcomes[0].offer)
        assertEquals(TranscriptionEngine.ACCURATE, outcomes[1].offer)

        r.start("r") // a plain tap now runs the other engine, not the failing one a third time
        assertEquals(TranscriptionEngine.ACCURATE, engines[2])
        r.start("r", engine = TranscriptionEngine.ACCURATE) // the offer button
        assertEquals(TranscriptionEngine.ACCURATE, engines[3])
        assertNull(outcomes[3].offer) // nothing left to offer

        r.start("r") // both engines failed twice: no run, the last failure is shown again
        assertEquals(4, engines.size)
        assertEquals(5, outcomes.size)
        assertEquals("No speech detected in this recording", outcomes[4].message)
    }

    @Test fun aStoppedVeryQuietFileStillOffersBoost() = runTest {
        coEvery { service.transcribe(any(), any(), any()) } answers {
            engines += thirdArg<TranscriptionEngine?>()
            TranscriptionResult.Error("We could not hear enough speech.", quiet = true, code = "quiet", content = true)
        }
        val r = runner()
        val outcomes = mutableListOf<TranscriptionRunner.Outcome.Failed>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { r.outcomes.collect { outcomes += it as TranscriptionRunner.Outcome.Failed } }
        repeat(5) { r.start("r") }
        assertEquals(4, engines.size) // 5th tap did not run
        assertTrue(outcomes[4].quiet) // but the card still offers "Try again with boost"
        r.start("r", boost = true) // boosted runs are counted separately, so boost still runs
        assertEquals(5, engines.size)
    }

    @Test fun transientFailuresAreNotCounted() = runTest {
        coEvery { service.transcribe(any(), any(), any()) } answers {
            engines += thirdArg<TranscriptionEngine?>()
            TranscriptionResult.Error("Could not download", code = "model_download")
        }
        val r = runner()
        repeat(4) { r.start("r") }
        assertEquals(List(4) { TranscriptionEngine.FAST }, engines)
    }
}

class RepeatGuardTest {
    private class MapStore : PendingTranscription.Store {
        val m = HashMap<String, String?>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String?) { m[key] = value }
    }

    @Test fun countsPerEngineLanguageAndBoostAndResetsOnSuccessOrUpdate() {
        val store = MapStore()
        val g = RepeatGuard(store, version = "1")
        g.recordFailure("a", TranscriptionEngine.FAST, "ENGLISH", false, "m1")
        g.recordFailure("a", TranscriptionEngine.FAST, "ENGLISH", false, "m2")
        assertTrue(g.exhausted("a", TranscriptionEngine.FAST, "ENGLISH", false))
        assertFalse(g.exhausted("a", TranscriptionEngine.FAST, "ENGLISH", true))
        assertFalse(g.exhausted("a", TranscriptionEngine.FAST, "SPANISH", false))
        assertFalse(g.exhausted("a", TranscriptionEngine.ACCURATE, "ENGLISH", false))
        assertEquals("m2", g.lastMessage("a"))
        assertFalse(RepeatGuard(store, version = "2").exhausted("a", TranscriptionEngine.FAST, "ENGLISH", false))
        val h = RepeatGuard(store, version = "2")
        h.recordFailure("b", TranscriptionEngine.FAST, "ENGLISH", false, "x")
        h.recordFailure("b", TranscriptionEngine.FAST, "ENGLISH", false, "x")
        h.clear("b")
        assertEquals(0, h.count("b", TranscriptionEngine.FAST, "ENGLISH", false))
        assertNull(h.lastMessage("b"))
    }

    @Test fun remembersWhetherTheLastFailureWasQuiet() {
        val g = RepeatGuard(MapStore(), version = "1")
        g.recordFailure("a", TranscriptionEngine.FAST, "ENGLISH", false, "q", quiet = true)
        assertTrue(g.lastQuiet("a"))
        g.recordFailure("a", TranscriptionEngine.ACCURATE, "ENGLISH", false, "n", quiet = false)
        assertFalse(g.lastQuiet("a"))
        g.recordFailure("a", TranscriptionEngine.ACCURATE, "ENGLISH", false, "q", quiet = true)
        g.clear("a")
        assertFalse(g.lastQuiet("a"))
    }
}

class AutoStartPolicyTest {
    @Test fun startsWhenTheModelIsThereOrOnWifi() {
        assertTrue(AutoStartPolicy.allows(0, metered = true))
        assertTrue(AutoStartPolicy.allows(375, metered = false))
    }

    @Test fun onMobileDataOnlyASmallFirstDownloadStartsOnItsOwn() {
        assertTrue(AutoStartPolicy.allows(41, metered = true)) // English Fast model
        assertFalse(AutoStartPolicy.allows(103, metered = true)) // an Accurate model
        assertFalse(AutoStartPolicy.allows(Int.MAX_VALUE, metered = true)) // size unknown
    }

    @Test fun theCommonFastModelsFitTheMobileDataLimit() {
        for (l in listOf(TranscriptionLanguage.ENGLISH, TranscriptionLanguage.SPANISH, TranscriptionLanguage.FRENCH, TranscriptionLanguage.GERMAN, TranscriptionLanguage.PORTUGUESE)) {
            val mb = l.vosk!!.sizeMb
            assertTrue("$l Fast model is $mb MB", mb <= AutoStartPolicy.METERED_MAX_DOWNLOAD_MB)
        }
    }
}

class PendingTranscriptionTest {
    private class MapStore : PendingTranscription.Store {
        val m = HashMap<String, String?>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String?) { m[key] = value }
    }

    @Test fun aFinishedRunLeavesNothingToResume() {
        val p = PendingTranscription(MapStore())
        p.begin("a"); p.end()
        assertNull(p.takeInterrupted())
    }

    @Test fun anUnfinishedRunIsHandedOutOnceThenNeverAgainForTheSameRecording() {
        val store = MapStore()
        PendingTranscription(store).begin("a")
        assertEquals("a", PendingTranscription(store).takeInterrupted())
        assertNull(PendingTranscription(store).takeInterrupted())
        PendingTranscription(store).begin("a") // the resumed run died too
        assertNull(PendingTranscription(store).takeInterrupted())
        PendingTranscription(store).begin("b")
        assertEquals("b", PendingTranscription(store).takeInterrupted())
    }
}
