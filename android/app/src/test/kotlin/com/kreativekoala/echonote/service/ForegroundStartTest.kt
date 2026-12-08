package com.kreativekoala.echonote.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ForegroundStartTest {
    @Test fun anAllowedStartIsReportedAsAllowed() {
        var ran = false
        var refused = false
        assertTrue(ForegroundStart.attempt(onRefused = { refused = true }) { ran = true })
        assertTrue(ran)
        assertFalse(refused)
    }

    @Test fun aSecurityExceptionFromStartForegroundIsRefusedNotThrown() {
        val boom = SecurityException("Starting FGS with type microphone requires permissions")
        var seen: Exception? = null
        assertFalse(ForegroundStart.attempt(onRefused = { seen = it }) { throw boom })
        assertSame(boom, seen)
    }

    @Test fun aNotAllowedStartIsRefusedNotThrown() {
        // ForegroundServiceStartNotAllowedException extends IllegalStateException.
        var count = 0
        assertFalse(ForegroundStart.attempt(onRefused = { count++ }) { throw IllegalStateException("startForegroundService() not allowed") })
        assertEquals(1, count)
    }

    @Test fun otherFailuresStillSurface() {
        try {
            ForegroundStart.attempt { throw IllegalArgumentException("a real bug") }
            fail("expected the exception to propagate")
        } catch (e: IllegalArgumentException) {
            assertEquals("a real bug", e.message)
        }
    }
}
