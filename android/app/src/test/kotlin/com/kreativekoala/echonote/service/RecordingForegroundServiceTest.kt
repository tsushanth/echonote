package com.kreativekoala.echonote.service

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/** stopService before the service has called startForeground crashes the app (ForegroundServiceDidNotStartInTimeException). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RecordingForegroundServiceTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private var controller: ServiceController<RecordingForegroundService>? = null

    /** Robolectric only records startForegroundService; this is the system delivering it. */
    private fun deliverStart(): RecordingForegroundService {
        val c = Robolectric.buildService(RecordingForegroundService::class.java, RecordingForegroundService.startIntent(app))
        controller = c
        return c.create().startCommand(0, 1).get()
    }

    @After fun tearDown() {
        RecordingForegroundService.stop(app)
        controller?.destroy()
        RecordingForegroundService.ledger.onServiceDestroyed()
    }

    @Test fun aStopBeforeStartForegroundIsLeftToTheService() {
        RecordingForegroundService.start(app)
        assertNotNull(shadowOf(app).nextStartedService)
        RecordingForegroundService.stop(app)
        assertNull("stopService before startForeground", shadowOf(app).nextStoppedService)

        val service = shadowOf(deliverStart())
        // The id, not the notification: removing the foreground state may clear the latter.
        assertEquals("startForeground must still be called", RecordingForegroundService.NOTIFICATION_ID, service.lastForegroundNotificationId)
        assertTrue(service.isForegroundStopped)
        assertTrue(service.isStoppedBySelf)
    }

    @Test fun aRunningServiceIsStoppedNormally() {
        RecordingForegroundService.start(app)
        val service = shadowOf(deliverStart())
        assertFalse(service.isStoppedBySelf)
        assertNull(shadowOf(app).nextStoppedService)

        RecordingForegroundService.stop(app)
        assertNotNull(shadowOf(app).nextStoppedService)
    }

    @Test fun aQuickSecondRecordingIsNotStoppedEarlyEither() {
        RecordingForegroundService.start(app)
        deliverStart()
        RecordingForegroundService.stop(app)
        assertNotNull(shadowOf(app).nextStoppedService)

        // The first service is not destroyed yet, and the second start has not been delivered.
        RecordingForegroundService.start(app)
        RecordingForegroundService.stop(app)
        assertNull(shadowOf(app).nextStoppedService)
    }

    /** Record, stop, record, first start delivered, stop: the second start still owes startForeground. */
    @Test fun aStopWhileASecondStartIsOnItsWayIsLeftToTheService() {
        RecordingForegroundService.start(app)
        RecordingForegroundService.stop(app)
        RecordingForegroundService.start(app)
        deliverStart()
        RecordingForegroundService.stop(app)
        assertNull("stopService while a start is on its way", shadowOf(app).nextStoppedService)
    }
}
