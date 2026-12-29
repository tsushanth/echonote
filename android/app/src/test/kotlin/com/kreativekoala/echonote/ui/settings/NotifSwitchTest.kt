package com.kreativekoala.echonote.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The "Transcript ready" switch follows Android's real notification permission. */
class NotifSwitchTest {
    @Test fun deniedPermissionShowsOffAndTheBlockedLine() {
        assertFalse(NotifSwitch.shown(pref = true, canPost = false))
        assertTrue(NotifSwitch.blocked(pref = true, canPost = false))
    }

    @Test fun allowedAndOnShowsOnWithNoBlockedLine() {
        assertTrue(NotifSwitch.shown(pref = true, canPost = true))
        assertFalse(NotifSwitch.blocked(pref = true, canPost = true))
    }

    @Test fun turnedOffByThePersonShowsNoBlockedLine() =
        assertFalse(NotifSwitch.blocked(pref = false, canPost = false))

    @Test fun turningOnAsksForPermissionWhenItStillCan() =
        assertEquals(NotifSwitch.TurnOn.ASK_PERMISSION, NotifSwitch.onTurnOn(canPost = false, canAsk = true))

    @Test fun turningOnAfterAPermanentDenialOpensSettings() =
        assertEquals(NotifSwitch.TurnOn.OPEN_SETTINGS, NotifSwitch.onTurnOn(canPost = false, canAsk = false))

    @Test fun turningOnWhenAllowedJustSetsIt() =
        assertEquals(NotifSwitch.TurnOn.SET, NotifSwitch.onTurnOn(canPost = true, canAsk = false))
}
