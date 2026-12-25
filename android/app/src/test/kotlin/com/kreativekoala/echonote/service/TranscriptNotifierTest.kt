package com.kreativekoala.echonote.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptNotifierTest {
    @Test fun readyNoticeOnlyWhenOffScreenPermittedAndSwitchedOn() {
        assertTrue(TranscriptNotifier.shouldPostReady(switchOn = true, appVisible = false, permitted = true))
        assertFalse(TranscriptNotifier.shouldPostReady(switchOn = true, appVisible = true, permitted = true))
        assertFalse(TranscriptNotifier.shouldPostReady(switchOn = false, appVisible = false, permitted = true))
        assertFalse(TranscriptNotifier.shouldPostReady(switchOn = true, appVisible = false, permitted = false))
    }

    @Test fun notificationEventsCarryClosedLabelsOnly() {
        val logged = mutableListOf<Pair<String, Map<String, String>>>()
        val sink = object : FunnelSink { override fun log(name: String, params: Map<String, String>) { logged += name to params } }
        val t = FunnelTracker(sink, object : OnceStore { override fun firstTime(key: String) = true })
        t.notifShown("transcript_ready")
        t.notifOpened("My secret meeting")
        t.notifPermission(false, "first_recording_stop")
        assertEquals("notif_shown" to mapOf("kind" to "transcript_ready"), logged[0])
        assertEquals("notif_opened" to mapOf("kind" to "other"), logged[1])
        assertEquals("notif_permission" to mapOf("result" to "denied", "source" to "first_recording_stop"), logged[2])
    }
}
