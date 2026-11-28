package com.kreativekoala.echonote.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectivityProbeTest {
    @Test fun noDefaultNetworkIsTheOnlyWayToSayOffline() {
        val cm = mockk<ConnectivityManager>()
        every { cm.activeNetwork } returns null
        assertFalse(ConnectivityProbe.isOnline(cm))
        every { cm.activeNetwork } returns mockk<Network>()
        assertTrue(ConnectivityProbe.isOnline(cm))
    }

    @Test fun everythingElseFailsOpen() {
        assertTrue("service missing", ConnectivityProbe.isOnline(null as ConnectivityManager?))
        val denied = mockk<ConnectivityManager>()
        every { denied.activeNetwork } throws SecurityException("ACCESS_NETWORK_STATE")
        assertTrue("permission or any other error", ConnectivityProbe.isOnline(denied))
        val ctx = mockk<Context>()
        every { ctx.getSystemService(Context.CONNECTIVITY_SERVICE) } throws IllegalStateException()
        assertTrue("context failure", ConnectivityProbe.isOnline(ctx))
        val other = mockk<Context>()
        every { other.getSystemService(Context.CONNECTIVITY_SERVICE) } returns "not a ConnectivityManager"
        assertTrue("unexpected service type", ConnectivityProbe.isOnline(other))
    }
}
