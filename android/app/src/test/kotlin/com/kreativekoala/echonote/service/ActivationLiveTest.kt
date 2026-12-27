package com.kreativekoala.echonote.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Activation push 1.15.30 (79): live words events, on-device language matching, abort releases a blocked recognizer. */
class ActivationLiveTest {
    private class Sink : FunnelSink {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        override fun log(name: String, params: Map<String, String>) { events += name to params }
    }
    private class Once : OnceStore {
        private val seen = mutableSetOf<String>()
        override fun firstTime(key: String) = seen.add(key)
        override fun seen(key: String) = key in seen
    }

    @Test fun liveEventsCarryClosedLabelsOnly() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.liveStarted("ondevice"); t.liveStarted("whisper")
        t.liveWordsShown("vosk"); t.liveWordsShown("vosk")
        t.liveFailed("ondevice", "recorder_silenced"); t.liveFailed("ondevice", "some free text")
        t.liveUnavailable("language_not_installed")
        t.pickFileTapped("first_run"); t.pickFileResult("first_run", "ok"); t.pickFileResult("x", "weird")
        val e = s.events
        assertEquals("live_started" to mapOf("engine" to "ondevice"), e[0])
        assertEquals(mapOf("engine" to "other"), e[1].second)
        assertEquals(1, e.count { it.first == "first_live_words_shown" })
        assertEquals(2, e.count { it.first == "live_words_shown" })
        assertEquals(mapOf("engine" to "ondevice", "reason" to "recorder_silenced"), e.first { it.first == "live_failed" }.second)
        assertEquals(mapOf("engine" to "ondevice", "reason" to "other"), e.last { it.first == "live_failed" }.second)
        assertEquals(mapOf("reason" to "language_not_installed"), e.first { it.first == "live_unavailable" }.second)
        assertEquals(mapOf("source" to "first_run"), e.first { it.first == "pick_file_tapped" }.second)
        assertEquals(mapOf("source" to "other", "result" to "other"), e.last { it.first == "pick_file_result" }.second)
    }

    @Test fun everyEngineReasonIsAnAllowedLabel() {
        for (r in listOf("recorder_silenced", "pipe", "ended", "no_recognizer", "language_not_installed", "no_support_answer"))
            assertTrue(r, r in FunnelTracker.LIVE_REASONS)
        for (code in 1..15) assertTrue(OnDeviceLiveRecognizer.errorReason(code) in FunnelTracker.LIVE_REASONS)
    }

    @Test fun installedLanguageMatching() {
        assertEquals("en-US", OnDeviceLiveRecognizer.pickInstalledTag("en-US", listOf("de-DE", "en-US", "en-GB")))
        assertEquals("en-GB", OnDeviceLiveRecognizer.pickInstalledTag("en-US", listOf("de-DE", "en-GB")))
        assertEquals("pt-BR", OnDeviceLiveRecognizer.pickInstalledTag("pt-PT", listOf("pt-BR")))
        assertEquals("ar-EG", OnDeviceLiveRecognizer.pickInstalledTag("ar", listOf("ar-EG")))
        assertNull(OnDeviceLiveRecognizer.pickInstalledTag("fr-FR", listOf("en-US")))
        assertNull(OnDeviceLiveRecognizer.pickInstalledTag("fr-FR", emptyList()))
    }

    /** A recognizer stuck inside accept() (e.g. a pipe nobody reads) is released by stop() through abort(). */
    @Test fun stopAbortsARecognizerBlockedInAccept() {
        val released = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val rec = object : LiveRecognizer {
            override fun accept(buf: ByteArray, len: Int): LiveHypothesis { gate.await(); throw IllegalStateException("aborted") }
            override fun close() {}
            override fun abort() { gate.countDown() }
        }
        val src = object : LiveAudioSource {
            override fun start() {}
            override fun read(buf: ByteArray): Int { Thread.sleep(2); return buf.size }
            override fun stop() {}
            override fun release() { released.countDown() }
        }
        val s = LiveTranscriptSession(src, rec, LiveTranscriptAccumulator(), {}, {}, { closed.countDown() })
        s.start()
        Thread.sleep(50)
        s.stop()
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertTrue(released.await(1, TimeUnit.SECONDS))
    }
}
