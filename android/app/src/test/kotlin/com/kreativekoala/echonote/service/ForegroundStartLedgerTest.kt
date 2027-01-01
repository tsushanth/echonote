package com.kreativekoala.echonote.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A service must never be stopped between a startForegroundService and that start's startForeground: Android kills the app
 * for it with ForegroundServiceDidNotStartInTimeException (ReadAloud h-e3e87c38d9, ListenAI #394).
 */
class ForegroundStartLedgerTest {

    @Test fun stopBeforeTheServiceIsForeground_isLeftToTheService() {
        val l = ForegroundStartLedger()
        l.begin(); l.startRequested()
        assertFalse("must not stopService while the start is on its way", l.end())
        assertTrue("the service stops itself after startForeground", l.onStartHandled(allowed = true))
    }

    @Test fun normalRun_stopsWithStopService() {
        val l = ForegroundStartLedger()
        l.begin(); l.startRequested()
        assertFalse("still recording: keep running", l.onStartHandled(allowed = true))
        assertTrue(l.end())
        assertFalse("cleared at once, before onDestroy", l.inForeground)
    }

    /** Record, stop, record, (first start arrives), stop: the second start still owes startForeground. */
    @Test fun secondStartOnItsWayWhileForeground_blocksStopService() {
        val l = ForegroundStartLedger()
        l.begin(); l.startRequested()
        assertFalse(l.end())
        l.begin(); l.startRequested()
        assertFalse("first onStartCommand: the second recording is going on", l.onStartHandled(allowed = true))
        assertTrue(l.inForeground)
        assertFalse("the second start has not reached startForeground yet", l.end())
        assertTrue("second onStartCommand keeps the promise, then stops", l.onStartHandled(allowed = true))
        assertEquals(0, l.pendingStarts)
    }

    @Test fun refusedStartForeground_stopsTheService() {
        val l = ForegroundStartLedger()
        l.begin(); l.startRequested()
        assertTrue(l.onStartHandled(allowed = false))
        assertFalse(l.inForeground)
        assertFalse("nothing to stopService", l.end())
    }

    @Test fun refusedStartForegroundService_owesNothing() {
        val l = ForegroundStartLedger()
        l.begin() // startForegroundService threw: startRequested is not called
        assertFalse(l.end())
        assertEquals(0, l.pendingStarts)
    }

    @Test fun destroyClearsTheState() {
        val l = ForegroundStartLedger()
        l.begin(); l.startRequested(); l.onStartHandled(true)
        l.onServiceDestroyed()
        assertFalse(l.inForeground)
        assertFalse(l.end())
    }
}
