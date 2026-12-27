package com.kreativekoala.echonote.service

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import com.kreativekoala.echonote.data.model.TranscriptionEngine
import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.data.repository.SettingsRepository
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.FakeTransport
import com.kreativekoala.echonote.diagnostics.ctx
import com.kreativekoala.echonote.diagnostics.testEngine
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.vosk.Model
import org.vosk.Recognizer

/**
 * The Fast (Vosk) path end to end with a fake decoder and recognizer: which reason a transcription without text reports.
 * Up to 1.15.13 every recording without words was reported as `no_audio`, as if the file could not be read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NoWordsReportTest {
    @get:Rule val tmp = TemporaryFolder()
    private val transport = FakeTransport()
    private val recognizer = mockk<Recognizer>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        FailureReporter.replaceEngineForTest(testEngine(transport))
        mockkStatic(SystemClock::class, Log::class)
        every { SystemClock.elapsedRealtime() } returns 0L
        every { Log.i(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } answers { throw AssertionError("unexpected decode error", thirdArg()) }
        every { recognizer.setWords(any()) } returns Unit
        every { recognizer.acceptWaveForm(any<ByteArray>(), any()) } returns false
        every { recognizer.finalResult } returns """{"text" : ""}""" // what Vosk returns for silence
        every { recognizer.close() } returns Unit
    }

    @After
    fun tearDown() {
        FailureReporter.replaceEngineForTest(null)
        unmockkAll()
        Dispatchers.resetMain()
    }

    /**
     * A file whose decoder hands out [seconds] of 16 kHz mono silence; [track] false = no audio track in it.
     * [lateBy] > 0: the decoder first answers "try again later" that many times, as a slow decoder does after the input
     * ended, and then hands out its audio with the end-of-stream flag on the last buffer.
     */
    private fun decoder(seconds: Int, track: Boolean = true, lateBy: Int = 0, amplitude: Short = 0) {
        val format = mockk<MediaFormat>()
        every { format.getString(MediaFormat.KEY_MIME) } returns "audio/mp4a-latm"
        every { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) } returns 16_000
        every { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) } returns 1
        every { format.containsKey(any()) } returns false
        mockkConstructor(MediaExtractor::class)
        every { anyConstructed<MediaExtractor>().setDataSource(any<String>()) } returns Unit
        every { anyConstructed<MediaExtractor>().trackCount } returns if (track) 1 else 0
        every { anyConstructed<MediaExtractor>().getTrackFormat(any()) } returns format
        every { anyConstructed<MediaExtractor>().selectTrack(any()) } returns Unit
        every { anyConstructed<MediaExtractor>().readSampleData(any(), any()) } returns -1
        every { anyConstructed<MediaExtractor>().release() } returns Unit
        val codec = mockk<MediaCodec>(relaxed = true)
        every { codec.dequeueInputBuffer(any()) } returns 0
        var late = lateBy
        var left = seconds
        every { codec.start() } answers { left = seconds; Unit } // every decode of the file hands out the whole file
        every { codec.dequeueOutputBuffer(any(), any()) } answers {
            when {
                late-- > 0 -> MediaCodec.INFO_TRY_AGAIN_LATER
                left-- > 0 -> {
                    firstArg<MediaCodec.BufferInfo>().size = 32_000
                    if (lateBy > 0 && left == 0) firstArg<MediaCodec.BufferInfo>().flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    0
                }
                else -> MediaCodec.INFO_TRY_AGAIN_LATER
            }
        }
        every { codec.getOutputBuffer(any()) } answers {
            val buf = ByteBuffer.allocate(32_000).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (amplitude != 0.toShort()) {
                var sign = 1
                while (buf.hasRemaining()) { buf.putShort((amplitude * sign).toShort()); sign = -sign }
                buf.clear()
            }
            buf
        }
        mockkStatic(MediaCodec::class)
        every { MediaCodec.createDecoderByType(any()) } returns codec
    }

    private fun transcribe(): JSONObject = run {
        val context = mockk<Context>(relaxed = true)
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.transcriptionLanguage } returns flowOf(TranscriptionLanguage.ENGLISH)
        every { settings.transcriptionEngine } returns flowOf(TranscriptionEngine.FAST)
        val service = TranscriptionService(context, mockk(relaxed = true), settings).apply { newRecognizer = { recognizer } }
        val cache = TranscriptionService::class.java.getDeclaredField("modelCache").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (cache.get(service) as MutableMap<TranscriptionLanguage, Model>)[TranscriptionLanguage.ENGLISH] = mockk(relaxed = true)
        runTest { assertTrue(service.transcribe(tmp.newFile("Secret meeting.m4a").path) is TranscriptionResult.Error) }
        assertFalse(transport.bodies.single().contains("Secret"))
        transport.reports.single()
    }

    @Test
    fun audioWithoutWordsIsAnEmptyResultNotMissingAudio() {
        decoder(seconds = 12)
        val report = transcribe()
        assertEquals("transcription.run", report.getString("flow"))
        assertEquals("empty_result", report.getString("message"))
        assertEquals("VOSK", report.ctx("engine"))
        assertEquals("10s_1m", report.ctx("duration"))
    }

    /** Up to 1.15.13 decoding stopped at the first empty poll after the input ended, losing a slow decoder's audio. */
    @Test
    fun aSlowDecoderIsDrainedInsteadOfReportedAsNoAudio() {
        decoder(seconds = 12, lateBy = 5)
        val report = transcribe()
        assertEquals("empty_result", report.getString("message"))
        assertEquals("10s_1m", report.ctx("duration"))
    }

    /**
     * Up to 1.15.29 the Fast engine heard quiet speech at its recorded level only, gave nothing back and reported
     * `empty_result` ("No speech"), while the Accurate engines turn every window up first. Now it retries once turned up.
     */
    @Test
    fun quietSpeechIsTurnedUpAndTranscribedOnTheFastEngine() {
        decoder(seconds = 12, amplitude = 300) // about -41 dBFS: quiet, but well above the silence gate
        // A recognizer that only makes out words at a normal speaking level.
        every { recognizer.acceptWaveForm(any<ByteArray>(), any()) } answers {
            val bytes = firstArg<ByteArray>()
            (0 until secondArg<Int>() / 2).any { i ->
                kotlin.math.abs(((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xFF)).toShort().toInt()) >= 2000
            }
        }
        every { recognizer.result } returns """{"text" : "hello there"}"""
        val context = mockk<Context>(relaxed = true)
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.transcriptionLanguage } returns flowOf(TranscriptionLanguage.ENGLISH)
        every { settings.transcriptionEngine } returns flowOf(TranscriptionEngine.FAST)
        val service = TranscriptionService(context, mockk(relaxed = true), settings).apply { newRecognizer = { recognizer } }
        val cache = TranscriptionService::class.java.getDeclaredField("modelCache").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (cache.get(service) as MutableMap<TranscriptionLanguage, Model>)[TranscriptionLanguage.ENGLISH] = mockk(relaxed = true)
        runTest {
            val result = service.transcribe(tmp.newFile("quiet.m4a").path)
            assertTrue("expected a transcript, got $result", result is TranscriptionResult.Success)
            assertTrue((result as TranscriptionResult.Success).text.startsWith("hello there"))
        }
        assertTrue("nothing failed, so nothing is reported", transport.reports.isEmpty())
    }

    @Test
    fun aDecoderThatYieldsNoSamplesIsNoAudio() {
        decoder(seconds = 0)
        assertEquals("no_audio", transcribe().getString("message"))
    }

    @Test
    fun aFileWithoutAnAudioTrackIsNoAudio() {
        decoder(seconds = 12, track = false)
        assertEquals("no_audio", transcribe().getString("message"))
    }
}
