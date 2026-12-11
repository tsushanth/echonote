package com.kreativekoala.echonote.service

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackSpeedClampTest {
    @Test
    fun speedsInRangeAreKept() {
        assertEquals(1.0f, AudioPlayerService.clampSpeed(1.0f))
        assertEquals(1.5f, AudioPlayerService.clampSpeed(1.5f))
        assertEquals(0.5f, AudioPlayerService.clampSpeed(0.5f))
        assertEquals(2.0f, AudioPlayerService.clampSpeed(2.0f))
    }

    @Test
    fun storedSpeedsOutOfRangeAreClamped() {
        assertEquals(0.5f, AudioPlayerService.clampSpeed(0.1f))
        assertEquals(0.5f, AudioPlayerService.clampSpeed(-3f))
        assertEquals(2.0f, AudioPlayerService.clampSpeed(9f))
        assertEquals(2.0f, AudioPlayerService.clampSpeed(Float.POSITIVE_INFINITY))
    }

    @Test
    fun nanFallsBackToNormalSpeed() {
        assertEquals(1.0f, AudioPlayerService.clampSpeed(Float.NaN))
    }
}
