package com.kreativekoala.echonote.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePromptPolicyTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L

    private fun ask(
        installerIsPlay: Boolean = true,
        updateAvailable: Boolean = true,
        flexibleAllowed: Boolean = true,
        stalenessDays: Int? = 3,
        versionCode: Int = 61,
        lastPromptedVersion: Int = 0,
        lastPromptedAtMillis: Long = 0L,
        nowMillis: Long = now,
        canInterrupt: Boolean = true,
    ) = UpdatePromptPolicy.shouldPrompt(
        installerIsPlay, updateAvailable, flexibleAllowed, stalenessDays, versionCode,
        lastPromptedVersion, lastPromptedAtMillis, nowMillis, canInterrupt,
    )

    @Test fun promptsWhenEverythingAllows() = assertTrue(ask())

    @Test fun canInterruptDefaultsToTrue() {
        assertTrue(UpdatePromptPolicy.shouldPrompt(true, true, true, 3, 61, 0, 0L, now))
    }

    @Test fun neverOutsideGooglePlay() = assertFalse(ask(installerIsPlay = false))

    @Test fun needsAnAvailableUpdate() = assertFalse(ask(updateAvailable = false))

    @Test fun needsFlexibleToBeAllowed() = assertFalse(ask(flexibleAllowed = false))

    @Test fun updateOutForLessThanTwoDaysWaits() {
        assertFalse(ask(stalenessDays = 0))
        assertFalse(ask(stalenessDays = 1))
    }

    @Test fun twoDaysOrMoreIsEnough() {
        assertTrue(ask(stalenessDays = 2))
        assertTrue(ask(stalenessDays = 40))
    }

    @Test fun unknownStalenessIsAllowed() = assertTrue(ask(stalenessDays = null))

    @Test fun sameVersionWithinSevenDaysIsNotAskedAgain() {
        assertFalse(ask(lastPromptedVersion = 61, lastPromptedAtMillis = now - 1))
        assertFalse(ask(lastPromptedVersion = 61, lastPromptedAtMillis = now - 6 * day))
        assertFalse(ask(lastPromptedVersion = 61, lastPromptedAtMillis = now))
    }

    @Test fun sameVersionIsAskedAgainAfterSevenDays() {
        assertTrue(ask(lastPromptedVersion = 61, lastPromptedAtMillis = now - 7 * day))
        assertTrue(ask(lastPromptedVersion = 61, lastPromptedAtMillis = now - 30 * day))
    }

    @Test fun aNewerVersionIsAskedImmediatelyEvenIfAnOlderOneWasJustPrompted() {
        assertTrue(ask(versionCode = 62, lastPromptedVersion = 61, lastPromptedAtMillis = now - 1))
    }

    @Test fun aClockSetBackDoesNotSilenceThePromptForever() {
        assertTrue(ask(lastPromptedVersion = 61, lastPromptedAtMillis = now + 400 * day))
    }

    @Test fun neverWhenTheAppCannotBeInterrupted() = assertFalse(ask(canInterrupt = false))

    @Test fun cannotInterruptBeatsEveryOtherGoAhead() {
        assertFalse(ask(canInterrupt = false, stalenessDays = null, lastPromptedVersion = 0))
    }

    @Test fun flexibleIsTheOnlyFlowWhileImmediateIsOff() {
        assertFalse(UpdatePromptPolicy.IMMEDIATE_ENABLED)
        for (priority in 0..5) assertEquals(UpdateFlow.FLEXIBLE, UpdatePromptPolicy.chooseFlow(priority))
    }

    @Test fun immediateNeedsPriorityFourOrHigherAndTheSwitchOn() {
        assertEquals(UpdateFlow.FLEXIBLE, UpdatePromptPolicy.chooseFlow(3, immediateEnabled = true))
        assertEquals(UpdateFlow.IMMEDIATE, UpdatePromptPolicy.chooseFlow(4, immediateEnabled = true))
        assertEquals(UpdateFlow.IMMEDIATE, UpdatePromptPolicy.chooseFlow(5, immediateEnabled = true))
    }
}
