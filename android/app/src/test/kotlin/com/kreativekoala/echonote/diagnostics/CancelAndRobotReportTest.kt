package com.kreativekoala.echonote.diagnostics

import android.content.Context
import android.content.pm.InstallSourceInfo
import android.content.pm.PackageManager
import com.kreativekoala.echonote.lifecycle.LifecycleReporter
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.UnknownHostException
import kotlin.coroutines.cancellation.CancellationException

/** (a) A cancelled or offline transcription neither reports nor raises the "it failed" question. (c) Reports carry the installer. */
class CancelAndRobotReportTest {
    private val transport = FakeTransport()

    @Before
    fun setUp() {
        FailureReporter.replaceEngineForTest(testEngine(transport))
        mockkObject(LifecycleReporter)
        every { LifecycleReporter.onFailure(any()) } returns Unit
    }

    @After
    fun tearDown() {
        FailureReporter.replaceEngineForTest(null)
        unmockkAll()
    }

    @Test
    fun cancellationIsNotReportedAndAsksNothing() {
        FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, CancellationException("cancelled"), ReportReason.EXCEPTION)
        FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, RuntimeException("wrapped", CancellationException("x")), ReportReason.EXCEPTION)
        assertTrue(transport.bodies.isEmpty())
        verify(exactly = 0) { LifecycleReporter.onFailure(any()) }
    }

    @Test
    fun offlineIsNotReportedAndAsksNothing() {
        FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, UnknownHostException("host"), ReportReason.EXCEPTION)
        assertTrue(transport.bodies.isEmpty())
        verify(exactly = 0) { LifecycleReporter.onFailure(any()) }
    }

    @Test
    fun aRealFailureStillReportsAndAsks() {
        FailureReporter.failure(ReportFlow.TRANSCRIPTION_RUN, IllegalStateException("boom"), ReportReason.EXCEPTION)
        assertEquals(1, transport.bodies.size)
        verify(exactly = 1) { LifecycleReporter.onFailure(ReportFlow.TRANSCRIPTION_RUN) }
        assertFalse(FailureReporter.shouldIgnore(IllegalStateException("boom")))
    }

    @Test
    fun reportContextCarriesTheInstaller() {
        val body = ReportPayload.build("failure", "1.15.19", ReportFlow.TRANSCRIPTION_RUN, null, ReportReason.EXCEPTION, emptyMap(),
            DeviceInfo("OnePlus IN2023", "11", 30, "com.android.vending"))
        assertEquals("com.android.vending", JSONObject(body).getJSONObject("context").getString("installer"))
        val none = ReportPayload.build("failure", "1.15.19", ReportFlow.TRANSCRIPTION_RUN, null, ReportReason.EXCEPTION, emptyMap(), TEST_DEVICE)
        assertFalse(JSONObject(none).getJSONObject("context").has("installer"))
    }

    @Test
    fun installerIsReadFromThePackageManagerAndNoneWhenMissing() {
        val pm = mockk<PackageManager>()
        val ctx = mockk<Context> { every { packageManager } returns pm; every { packageName } returns "com.kreativekoala.echonote" }
        @Suppress("DEPRECATION")
        every { pm.getInstallerPackageName(any()) } returns "com.android.vending"
        every { pm.getInstallSourceInfo(any()) } returns mockk<InstallSourceInfo> { every { installingPackageName } returns "com.android.vending" }
        assertEquals("com.android.vending", FailureReporter.installerOf(ctx))
        @Suppress("DEPRECATION")
        every { pm.getInstallerPackageName(any()) } returns null
        every { pm.getInstallSourceInfo(any()) } throws PackageManager.NameNotFoundException()
        assertEquals("none", FailureReporter.installerOf(ctx))
    }
}
