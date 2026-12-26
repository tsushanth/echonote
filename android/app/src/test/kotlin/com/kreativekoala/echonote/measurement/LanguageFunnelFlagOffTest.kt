package com.kreativekoala.echonote.measurement

import android.app.Application
import com.kreativekoala.echonote.modeldl.DownloadErrorCode
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import com.kreativekoala.echonote.service.AsrEngine
import com.kreativekoala.echonote.service.FunnelSink
import com.kreativekoala.echonote.service.FunnelTracker
import com.kreativekoala.echonote.service.OnceStore
import io.mockk.Called
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.GlobalScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

/** With the flag off (or no flag address at all) the funnel behaves exactly as it did before the language funnel existed,
 * except that model downloads are reported without language labels since 1.15.25. */
@Suppress("OPT_IN_USAGE")
class LanguageFunnelFlagOffTest {
    private class Sink : FunnelSink {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        val properties = mutableListOf<Pair<String, String?>>()
        override fun log(name: String, params: Map<String, String>) { events += name to params }
        override fun setUserProperty(name: String, value: String) { properties += name to value }
    }
    private class Once : OnceStore {
        val asked = mutableListOf<String>()
        private val seen = mutableSetOf<String>()
        override fun firstTime(key: String): Boolean { asked += key; return seen.add(key) }
    }

    /** A gate that is off and fails the test if anything else about it is asked. */
    private object OffAndSilent : FunnelGate {
        override fun on() = false
        override fun uiLanguage(): String = error("must not be asked while off")
        override fun transcriptionLanguage(): String? = error("must not be asked while off")
    }

    private fun legacyScript(t: FunnelTracker) {
        t.recordingStarted(); t.recordingStarted()
        t.recordingCompleted(5_000); t.recordingCompleted(70_000)
        t.transcriptionStarted()
        t.transcriptionCompleted(); t.transcriptionCompleted()
        t.transcriptionFailed("No speech detected in this recording")
        t.shared("transcript"); t.shared("recording")
    }

    private val legacyEvents = listOf(
        "first_recording_started" to emptyMap(),
        "recording_started" to emptyMap(),
        "recording_started" to emptyMap(),
        "first_recording_completed" to mapOf("duration" to "lt_10s"),
        "recording_completed" to mapOf("duration" to "lt_10s"),
        "recording_completed" to mapOf("duration" to "1_5m"),
        "transcription_started" to emptyMap(),
        "first_transcription_completed" to emptyMap(),
        "transcription_completed" to emptyMap(),
        "transcription_completed" to emptyMap(),
        "transcription_failed" to mapOf("error_code" to "no_speech"),
        "first_share" to mapOf("what" to "transcript"),
        "share" to mapOf("what" to "transcript"),
        "share" to mapOf("what" to "recording"),
    )

    private val legacyOnceKeys = listOf(
        "recording_started", "recording_started", "recording_completed", "recording_completed",
        "transcription_completed", "transcription_completed", "shared", "shared"
    )

    @Test fun defaultGateEmitsExactlyTheEventsOfTheOldTracker() {
        val s = Sink(); val o = Once()
        legacyScript(FunnelTracker(s, o))
        assertEquals(legacyEvents, s.events)
        assertEquals(legacyOnceKeys, o.asked)
        assertEquals(emptyList<Pair<String, String?>>(), s.properties)
    }

    @Test fun anOffGateIsTheSameAsNoGateEvenWhenTheNewArgumentsArePassed() {
        val s = Sink(); val o = Once()
        val t = FunnelTracker(s, o, OffAndSilent)
        t.recordingStarted(); t.recordingStarted()
        t.recordingCompleted(5_000); t.recordingCompleted(70_000)
        t.transcriptionStarted()
        t.transcriptionCompleted(AsrEngine.STARLING, 90_000); t.transcriptionCompleted(AsrEngine.VOSK, 1_000)
        t.transcriptionFailed("No speech detected in this recording")
        t.shared("transcript"); t.shared("recording")
        assertEquals(legacyEvents, s.events)
        assertEquals(legacyOnceKeys, o.asked)
    }

    @Test fun theNewEntryPointsDoNothingWhileOff() {
        val s = Sink(); val o = Once()
        val t = FunnelTracker(s, o, OffAndSilent)
        t.firstLaunch()
        t.installReferrer("ads", "exp100_c")
        t.languageProperties()
        assertEquals(emptyList<Pair<String, Map<String, String>>>(), s.events)
        assertEquals(emptyList<Pair<String, String?>>(), s.properties)
        assertEquals("nothing may be stored while off", emptyList<String>(), o.asked)
    }

    /** Since 1.15.25 model downloads are reported with the flag off too, but without any language label (and nothing stored). */
    @Test fun aDownloadWhileOffSendsClosedLabelsWithoutLanguages() {
        val s = Sink(); val o = Once()
        val t = FunnelTracker(s, o, OffAndSilent)
        var ran = 0
        val result = t.trackModelDownload({ ModelDownloadInfo("indonesian", "starling", "150_300mb", "1_2gb") }) { ran++; "done" }
        assertEquals("done", result)
        assertEquals(1, ran)
        val base = mapOf("engine" to "starling", "size" to "150_300mb", "free" to "1_2gb")
        assertEquals(listOf("model_download_started" to base, "model_download_completed" to base), s.events)
        assertEquals(emptyList<Pair<String, String?>>(), s.properties)
        assertEquals(emptyList<String>(), o.asked)

        val failed = Sink()
        try {
            FunnelTracker(failed, Once(), OffAndSilent).trackModelDownload({ ModelDownloadInfo("indonesian", "starling", "150_300mb", "1_2gb") }) {
                throw ModelDownloadException(DownloadErrorCode.NO_SPACE)
            }
            error("no throw")
        } catch (_: ModelDownloadException) { }
        assertEquals(listOf("model_download_started", "model_download_failed"), failed.events.map { it.first })
        assertEquals("no_space", failed.events.last().second["reason"])
        assertFalse(failed.events.any { "lang" in it.second || "ui_lang" in it.second })
    }

    @Test fun aFailingDownloadStillThrowsTheSameExceptionWhileOff() {
        val t = FunnelTracker(Sink(), Once(), OffAndSilent)
        val boom = ModelDownloadException(DownloadErrorCode.OFFLINE)
        try { t.trackModelDownload({ error("unused") }) { throw boom }; error("should have thrown") } catch (e: ModelDownloadException) { assertSame(boom, e) }
    }

    @Test fun withoutAFlagAddressTheWiringTouchesNothing() {
        val app = mockk<Application>()
        LanguageFunnel.init(app, "", emptyFlow(), GlobalScope)
        LanguageFunnel.init(app, "   ", emptyFlow(), GlobalScope)
        Thread.sleep(300) // a (wrong) background start would have touched the application by now
        verify { app wasNot Called }
        assertFalse(LanguageFunnel.on())
        assertEquals(null, LanguageFunnel.transcriptionLanguage())
    }
}
