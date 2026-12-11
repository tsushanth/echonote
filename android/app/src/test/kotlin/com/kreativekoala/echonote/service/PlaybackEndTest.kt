package com.kreativekoala.echonote.service

import androidx.media3.common.Player
import io.mockk.every
import io.mockk.mockk
import io.mockk.verifyOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackEndTest {
    @Test
    fun endOfPlaybackPausesBeforeGoingBackToTheStart() {
        val player = mockk<Player>(relaxed = true)
        AudioPlayerService.stayPausedAtStart(player)
        // seekTo(0) alone leaves playWhenReady true and the recording starts again (a loop).
        verifyOrder {
            player.pause()
            player.seekTo(0)
        }
    }

    @Test
    fun skipButtonsAreFifteenSecondsLikeTheirLabels() {
        assertEquals(15_000L, AudioPlayerService.SKIP_FORWARD_MS)
        assertEquals(15_000L, AudioPlayerService.SKIP_BACK_MS)
    }
}
