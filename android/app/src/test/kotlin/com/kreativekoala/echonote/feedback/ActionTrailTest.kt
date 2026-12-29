package com.kreativekoala.echonote.feedback

import com.kreativekoala.echonote.diagnostics.FakeTransport
import com.kreativekoala.echonote.diagnostics.FailureSanitizer
import com.kreativekoala.echonote.diagnostics.MapStore
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import com.kreativekoala.echonote.diagnostics.ReporterEngine
import com.kreativekoala.echonote.diagnostics.TEST_DEVICE
import com.kreativekoala.echonote.diagnostics.ctx
import com.kreativekoala.echonote.measurement.ModelDownloadInfo
import com.kreativekoala.echonote.modeldl.DownloadCancelledException
import com.kreativekoala.echonote.modeldl.DownloadErrorCode
import com.kreativekoala.echonote.modeldl.ModelDownloadException
import com.kreativekoala.echonote.service.FunnelSink
import com.kreativekoala.echonote.service.FunnelTracker
import com.kreativekoala.echonote.service.OnceStore
import com.kreativekoala.echonote.service.TranscriptionResult
import com.kreativekoala.enjoy.SessionTrail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * "Enjoying ClearVoice?" context (owner 2026-12-29): each main action ends in SessionTrail with a fixed id, outcome and code, and
 * failure reports carry the install hash so a No can be joined to its failure. SessionTrail is a process-wide object, so each test
 * checks the last action it just recorded.
 */
class ActionTrailTest {
    private class Sink : FunnelSink { override fun log(name: String, params: Map<String, String>) {} }
    private class Once : OnceStore {
        private val seen = mutableSetOf<String>()
        override fun firstTime(key: String) = seen.add(key)
        override fun seen(key: String) = key in seen
    }
    private fun tracker() = FunnelTracker(Sink(), Once())
    private val info = { ModelDownloadInfo("en", "vosk", "lt_50", "gt_1g") }
    private fun last() = SessionTrail.snapshot()

    @Test fun transcriptionOutcomeUsesTheFixedCode() {
        ActionTrail.transcription(SessionTrail.start(ActionTrail.TRANSCRIBE), TranscriptionResult.Error("Some message with words", code = "no_speech"))
        assertEquals("transcribe", last()["last_action"])
        assertEquals("failed", last()["last_outcome"])
        assertEquals("no_speech", last()["last_error_code"])
        ActionTrail.transcription(SessionTrail.start(ActionTrail.TRANSCRIBE), TranscriptionResult.Success("hello"))
        assertEquals("ok", last()["last_outcome"])
        assertNull(last()["last_error_code"])
    }

    @Test fun modelDownloadOkFailedAndCancelled() {
        val t = tracker()
        t.trackModelDownload(info) { }
        assertEquals("model_download", last()["last_action"]); assertEquals("ok", last()["last_outcome"])
        try { t.trackModelDownload(info) { throw ModelDownloadException(DownloadErrorCode.NO_SPACE) }; fail() } catch (_: ModelDownloadException) {}
        assertEquals("failed", last()["last_outcome"]); assertEquals("no_space", last()["last_error_code"])
        try { t.trackModelDownload(info) { throw DownloadCancelledException() }; fail() } catch (_: DownloadCancelledException) {}
        assertEquals("cancelled", last()["last_outcome"])
    }

    @Test fun liveWordsOkOncePerRecordingThenFailureAndNotAvailable() {
        val t = tracker()
        t.recordingStarted()
        t.liveWordsShown("vosk")
        assertEquals("live_words", last()["last_action"]); assertEquals("ok", last()["last_outcome"])
        val before = last()["actions_session"]!!.toInt()
        t.liveWordsShown("vosk")
        assertEquals(before, last()["actions_session"]!!.toInt()) // the second words of one recording add nothing
        t.liveFailed("ondevice", "recorder_silenced")
        assertEquals("failed", last()["last_outcome"]); assertEquals("recorder_silenced", last()["last_error_code"])
        t.liveFailed("ondevice", "free text never passes")
        assertEquals("other", last()["last_error_code"])
        t.liveUnavailable("no_model_no_recognizer")
        assertEquals("not_available", last()["last_outcome"]); assertEquals("no_model_no_recognizer", last()["last_error_code"])
    }

    @Test fun transcriptEditSaves() {
        val t = tracker()
        t.editorSaveFailed("plain", "write")
        assertEquals("transcript_edit", last()["last_action"]); assertEquals("write", last()["last_error_code"])
        t.editorSaved("plain")
        assertEquals("ok", last()["last_outcome"])
    }

    @Test fun installHashIsTheOnlyIdTheSanitizerKeeps() {
        val hash = "0123456789abcdef0123456789abcdef"
        assertEquals(mapOf("install_hash" to hash), FailureSanitizer.context(mapOf("install_hash" to hash)))
        assertTrue(FailureSanitizer.context(mapOf("install_hash" to "someone@example.com")).isEmpty())
        assertTrue(FailureSanitizer.context(mapOf("install_hash" to hash.uppercase())).isEmpty())
        assertTrue(FailureSanitizer.context(mapOf("install_hash" to hash + "0")).isEmpty())
    }

    @Test fun failureAndCrashReportsCarryTheInstallHash() {
        val hash = "fedcba9876543210fedcba9876543210"
        val transport = FakeTransport()
        val engine = ReporterEngine("1.15.31", TEST_DEVICE, MapStore(), transport, { it.run() }, extraContext = { mapOf("install_hash" to hash) })
        engine.failure(ReportFlow.MODEL_DOWNLOAD, null, ReportReason.NO_SPACE, mapOf("model" to "nope"))
        assertEquals(hash, transport.reports.single().ctx("install_hash"))
    }

    @Test fun aThrowingExtraNeverStopsTheReport() {
        val transport = FakeTransport()
        val engine = ReporterEngine("1.15.31", TEST_DEVICE, MapStore(), transport, { it.run() }, extraContext = { error("boom") })
        engine.failure(ReportFlow.RECORDING_STOP, null, ReportReason.EMPTY_FILE)
        assertNull(transport.reports.single().ctx("install_hash"))
    }
}
