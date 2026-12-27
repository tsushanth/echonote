package com.kreativekoala.echonote.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareFunnelTest {
    private class Sink : FunnelSink {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        val props = mutableMapOf<String, String>()
        override fun log(name: String, params: Map<String, String>) { events += name to params }
        override fun setUserProperty(name: String, value: String) { props[name] = value }
    }
    private class Once : OnceStore {
        private val seen = mutableSetOf<String>()
        override fun firstTime(key: String) = seen.add(key)
        override fun seen(key: String) = key in seen
    }

    @Test fun shareBeforeTheAppWasEverOpenedMarksTheInstall() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.shareTargetOpened("whatsapp", 1)
        assertEquals("1", s.props["via_share"])
        assertEquals(mapOf("source" to "whatsapp", "files" to "1", "first_session" to "1"), s.events.single().second)
        t.shareTranscribed()
        assertEquals("1", s.events.last().second["first_session"])
    }

    @Test fun shareAfterTheAppWasOpenedIsNotAFirstSession() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.mainOpened()
        t.shareTargetOpened("whatsapp", 1)
        assertTrue(s.props.isEmpty())
        assertEquals("0", s.events.single().second["first_session"])
        t.shareTranscribed()
        assertEquals("0", s.events.last().second["first_session"])
    }

    @Test fun aSecondShareInTheSameFirstRunDoesNotCountAgain() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.shareTargetOpened("whatsapp", 1)
        t.shareTargetOpened("whatsapp", 1)
        assertEquals(listOf("1", "0"), s.events.map { it.second["first_session"] })
    }

    @Test fun sourcesAndReasonsAreWhitelisted() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.shareTargetOpened("com.secret.package", 12)
        assertEquals("other", s.events.single().second["source"])
        assertEquals("6_20", s.events.single().second["files"])
        t.shareDecode(ok = false, reason = "/storage/emulated/0/private.opus")
        assertEquals("share_decode_fail", s.events.last().first)
        assertEquals("other", s.events.last().second["reason"])
        t.shareDecode(ok = false, reason = "too_long")
        assertEquals("too_long", s.events.last().second["reason"])
        t.shareDecode(ok = true, reason = null)
        assertEquals("share_decode_ok", s.events.last().first)
        assertTrue(s.events.last().second.isEmpty())
    }

    @Test fun decodeEventsCarryClosedFileTypeLabels() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.shareDecode(ok = false, reason = "unreadable", container = "ogg", codec = "opus", stage = "configure")
        assertEquals(mapOf("container" to "ogg", "codec" to "opus", "reason" to "unreadable", "stage" to "configure"), s.events.last().second)
        t.shareDecode(ok = false, reason = "unreadable", container = "/sdcard/x.ogg", codec = "audio/secret", stage = "boom")
        assertEquals(mapOf("container" to "other", "codec" to "other", "reason" to "unreadable", "stage" to "other"), s.events.last().second)
        t.shareDecode(ok = true, reason = null, container = "amr_nb", codec = "amr_nb", decoder = "amr")
        assertEquals(mapOf("container" to "amr_nb", "codec" to "amr_nb", "decoder" to "amr"), s.events.last().second)
    }

    @Test fun transcriptionFailuresCarryTheirFixedCode() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.shareTranscriptionFailed("Nous n'avons pas entendu", code = "quiet")
        assertEquals("quiet", s.events.last().second["error_code"])
        t.shareTranscriptionFailed("x", code = "made_up")
        assertEquals("other", s.events.last().second["error_code"])
        t.transcriptionEngineOffer("accurate", tapped = true)
        assertEquals(mapOf("engine" to "accurate", "tapped" to "1"), s.events.last().second)
    }

    @Test fun transcriptFailureUsesFixedErrorCodes() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.shareTranscriptionFailed("Transcription failed: /storage/x/secret.ogg exploded")
        assertEquals("share_transcript_failed", s.events.single().first)
        assertEquals("other", s.events.single().second["error_code"])
        assertFalse(s.events.single().second.values.any { "secret" in it })
    }

    @Test fun completedCarriesBucketsOnly() {
        val s = Sink(); val t = FunnelTracker(s, Once())
        t.shareCompleted(importedCount = 3, failedCount = 0, retried = true)
        assertEquals(mapOf("files" to "2_5", "failed" to "0", "retried" to "1", "first_session" to "0"), s.events.single().second)
    }
}
