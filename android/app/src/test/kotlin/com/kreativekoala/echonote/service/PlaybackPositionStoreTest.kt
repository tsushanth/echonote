package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.service.PlaybackPositionStore.Companion.positionToKeep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackPositionStoreTest {
    private val hour = 3_600_000L

    @Test fun keepsAPositionMidRecording() {
        assertEquals(750_000L, positionToKeep(750_000L, hour)) // paused at 12:30
    }

    @Test fun clearsNearTheStart() {
        assertNull(positionToKeep(0L, hour))
        assertNull(positionToKeep(4_999L, hour))
        assertEquals(5_000L, positionToKeep(5_000L, hour))
    }

    @Test fun clearsNearTheEnd() {
        assertNull(positionToKeep(hour, hour))
        assertNull(positionToKeep(hour - 5_000L, hour))
        assertEquals(hour - 5_001L, positionToKeep(hour - 5_001L, hour))
    }

    @Test fun keepsAPositionWhenTheDurationIsNotKnownYet() {
        assertEquals(60_000L, positionToKeep(60_000L, 0L))
    }
}
