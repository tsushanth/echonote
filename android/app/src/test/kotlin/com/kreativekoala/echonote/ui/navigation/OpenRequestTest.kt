package com.kreativekoala.echonote.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenRequestTest {

    @Test fun widgetTapOpensTheRecorder() {
        assertEquals(
            OpenRequest(null, startRecording = true),
            OpenRequest.fromExtras(null, hasRecordingId = false, openList = false, startRecording = true)
        )
    }

    @Test fun appIconLaunchAsksForNothing() {
        assertNull(OpenRequest.fromExtras(null, hasRecordingId = false, openList = false, startRecording = false))
    }

    @Test fun sharedRecordingAndListStillWin() {
        assertEquals(OpenRequest("r1"), OpenRequest.fromExtras("r1", hasRecordingId = true, openList = false, startRecording = false))
        assertEquals(OpenRequest(null), OpenRequest.fromExtras(null, hasRecordingId = false, openList = true, startRecording = false))
    }
}
