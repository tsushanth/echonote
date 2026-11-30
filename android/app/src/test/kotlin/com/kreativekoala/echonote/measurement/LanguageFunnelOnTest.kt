package com.kreativekoala.echonote.measurement

import com.kreativekoala.echonote.modeldl.DownloadCancelledException
import com.kreativekoala.echonote.modeldl.DownloadErrorCode
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import com.kreativekoala.echonote.service.AsrEngine
import com.kreativekoala.echonote.service.FunnelSink
import com.kreativekoala.echonote.service.FunnelTracker
import com.kreativekoala.echonote.service.OnceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageFunnelOnTest {
    private class Sink : FunnelSink {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        val properties = mutableListOf<Pair<String, String?>>()
        override fun log(name: String, params: Map<String, String>) { events += name to params }
        override fun setUserProperty(name: String, value: String?) { properties += name to value }
    }
    private class Once : OnceStore {
        private val seen = mutableSetOf<String>()
        override fun firstTime(key: String) = seen.add(key)
    }
    private class On(var ui: String = "id", var tr: String? = "indonesian") : FunnelGate {
        override fun on() = true
        override fun uiLanguage() = ui
        override fun transcriptionLanguage() = tr
    }

    private val closed = Regex("^[a-z0-9_]{1,40}$")
    private val info = ModelDownloadInfo("indonesian", "starling", "150_300mb", "1_2gb")

    @Test fun firstRecordingEventsCarryTheTwoLanguages() {
        val s = Sink(); val t = FunnelTracker(s, Once(), On())
        t.recordingStarted(); t.recordingStarted(); t.recordingCompleted(5_000); t.recordingCompleted(5_000)
        assertEquals(listOf("first_recording_started" to mapOf("ui_lang" to "id", "lang" to "indonesian")), s.events.filter { it.first == "first_recording_started" })
        assertEquals(mapOf("duration" to "lt_10s", "ui_lang" to "id", "lang" to "indonesian"), s.events.first { it.first == "first_recording_completed" }.second)
        // only the first one carries the labels; later ones are as before
        assertEquals(emptyMap<String, String>(), s.events.filter { it.first == "recording_started" }.map { it.second }.distinct().single())
    }

    @Test fun transcriptionCompletedCarriesEngineLanguageAndDurationBucket() {
        val s = Sink(); val t = FunnelTracker(s, Once(), On())
        t.transcriptionStarted()
        t.transcriptionCompleted(AsrEngine.STARLING, 125_000)
        t.transcriptionCompleted(AsrEngine.WHISPER_SMALL, 5_000)
        val want1 = mapOf("ui_lang" to "id", "lang" to "indonesian", "engine" to "starling", "duration" to "1_5m")
        assertEquals(listOf("transcription_started", "first_transcription_completed", "transcription_completed", "transcription_completed"), s.events.map { it.first })
        assertEquals(mapOf("ui_lang" to "id", "lang" to "indonesian"), s.events[0].second)
        assertEquals(want1, s.events[1].second)
        assertEquals(want1, s.events[2].second)
        assertEquals(mapOf("ui_lang" to "id", "lang" to "indonesian", "engine" to "whisper_small", "duration" to "lt_10s"), s.events[3].second)
    }

    @Test fun unknownTranscriptionLanguageIsLeftOut() {
        val s = Sink(); FunnelTracker(s, Once(), On(tr = null)).transcriptionStarted()
        assertEquals(mapOf("ui_lang" to "id"), s.events.single().second)
    }

    @Test fun failureKeepsTheFixedErrorCodeAndAddsTheLanguages() {
        val s = Sink()
        FunnelTracker(s, Once(), On()).transcriptionFailed("Transcription failed: /storage/emulated/0/secret-name.m4a exploded")
        assertEquals(mapOf("error_code" to "other", "ui_lang" to "id", "lang" to "indonesian"), s.events.single().second)
    }

    @Test fun aDownloadReportsStartedThenCompleted() {
        val s = Sink()
        val out = FunnelTracker(s, Once(), On()).trackModelDownload({ info }) { 42 }
        assertEquals(42, out)
        val base = mapOf("lang" to "indonesian", "engine" to "starling", "size" to "150_300mb", "free" to "1_2gb", "ui_lang" to "id")
        assertEquals(listOf("model_download_started" to base, "model_download_completed" to base), s.events)
    }

    @Test fun aFailedDownloadReportsAFixedReasonAndRethrows() {
        val s = Sink()
        val t = FunnelTracker(s, Once(), On())
        try { t.trackModelDownload({ info }) { throw ModelDownloadException(DownloadErrorCode.NO_SPACE) }; error("no throw") } catch (_: ModelDownloadException) { }
        assertEquals(listOf("model_download_started", "model_download_failed"), s.events.map { it.first })
        assertEquals("no_space", s.events[1].second["reason"])
        assertEquals(setOf("lang", "engine", "size", "free", "ui_lang", "reason"), s.events[1].second.keys)
    }

    @Test fun anUnexpectedExceptionIsReportedWithoutItsMessage() {
        val s = Sink()
        try { FunnelTracker(s, Once(), On()).trackModelDownload({ info }) { throw IllegalStateException("/data/user/0/com.x/files/secret.onnx") }; error("no throw") } catch (_: IllegalStateException) { }
        assertEquals("exception", s.events.last().second["reason"])
        assertTrue(s.events.none { e -> e.second.values.any { it.contains("/") } })
    }

    @Test fun aCancelledDownloadIsNotAFailure() {
        val s = Sink()
        try { FunnelTracker(s, Once(), On()).trackModelDownload({ info }) { throw DownloadCancelledException() }; error("no throw") } catch (_: DownloadCancelledException) { }
        assertEquals(listOf("model_download_started"), s.events.map { it.first })
    }

    @Test fun firstLaunchFiresOncePerInstall() {
        val s = Sink(); val t = FunnelTracker(s, Once(), On())
        t.firstLaunch(); t.firstLaunch()
        assertEquals(listOf("first_launch" to mapOf("ui_lang" to "id")), s.events)
    }

    @Test fun installReferrerIsReportedOncePerInstallWithItsTwoLabels() {
        val s = Sink(); val t = FunnelTracker(s, Once(), On())
        t.installReferrer("ads", "exp100_c"); t.installReferrer("organic", "none")
        assertEquals(listOf("install_referrer" to mapOf("src" to "ads", "cmp" to "exp100_c", "ui_lang" to "id")), s.events)
        assertEquals(listOf<Pair<String, String?>>("install_src" to "ads", "install_cmp" to "exp100_c"), s.properties)
    }

    @Test fun languagePropertiesAreSetForEveryLaterEvent() {
        val s = Sink(); val g = On()
        FunnelTracker(s, Once(), g).languageProperties()
        assertEquals(listOf("ui_lang" to "id", "tr_lang" to "indonesian"), s.properties)
    }

    @Test fun everyParameterValueIsAShortClosedToken() {
        val s = Sink(); val t = FunnelTracker(s, Once(), On())
        t.firstLaunch(); t.recordingStarted(); t.recordingCompleted(400_000); t.transcriptionStarted()
        t.transcriptionCompleted(AsrEngine.OMNILINGUAL_300M, 2_000_000); t.transcriptionFailed("not enough memory")
        t.trackModelDownload({ info }) { }
        for ((name, params) in s.events) for ((k, v) in params) assertTrue("$name $k=$v", closed.matches(k) && closed.matches(v))
    }
}
