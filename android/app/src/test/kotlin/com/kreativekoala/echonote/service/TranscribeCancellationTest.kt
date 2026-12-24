package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.data.repository.SettingsRepository
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.FakeTransport
import com.kreativekoala.echonote.diagnostics.testEngine
import com.kreativekoala.echonote.lifecycle.LifecycleReporter
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** (b) Cancelling a transcription is control flow: it is rethrown, never turned into "transcription failed" or a report. */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscribeCancellationTest {
    @get:Rule val tmp = TemporaryFolder()
    private val transport = FakeTransport()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        FailureReporter.replaceEngineForTest(testEngine(transport))
        mockkObject(LifecycleReporter)
        mockkStatic(android.os.SystemClock::class, android.util.Log::class)
        every { android.os.SystemClock.elapsedRealtime() } returns 0L
        every { android.util.Log.i(any(), any()) } returns 0
        every { LifecycleReporter.onFailure(any()) } returns Unit
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        FailureReporter.replaceEngineForTest(null)
        unmockkAll()
    }

    @Test
    fun cancellationInsideTranscribeIsRethrownAndNotReported() = runTest {
        val file = tmp.newFile("rec.m4a").apply { writeBytes(ByteArray(16)) }
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.transcriptionLanguage } returns flow { throw CancellationException("screen left") }
        val service = TranscriptionService(mockk(relaxed = true), mockk(relaxed = true), settings)
        try {
            service.transcribe(file.absolutePath)
            fail("a cancelled transcription must not return a result")
        } catch (_: CancellationException) {
        }
        assertTrue(transport.bodies.isEmpty())
        verify(exactly = 0) { LifecycleReporter.onFailure(any()) }
        assertTrue(!service.isTranscribing.value)
    }
}
