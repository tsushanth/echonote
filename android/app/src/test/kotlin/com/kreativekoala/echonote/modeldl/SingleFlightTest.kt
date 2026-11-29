package com.kreativekoala.echonote.modeldl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class SingleFlightTest {
    @Test fun callersWithTheSameKeyNeverOverlap() {
        val inside = AtomicInteger(); val maxInside = AtomicInteger()
        val threads = List(4) { Thread { SingleFlight.run("same") { val n = inside.incrementAndGet(); maxInside.accumulateAndGet(n, ::maxOf); Thread.sleep(50); inside.decrementAndGet() } } }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        assertEquals(1, maxInside.get())
    }

    @Test fun aWaitingCallerCanBeCancelledWithoutEverRunning() {
        val held = CountDownLatch(1); val release = CountDownLatch(1)
        val holder = Thread { SingleFlight.run("busy") { held.countDown(); release.await() } }
        holder.start(); held.await()
        var ran = false
        try { SingleFlight.run("busy", isCancelled = { true }) { ran = true }; fail("expected cancellation") } catch (_: DownloadCancelledException) { }
        assertTrue(!ran)
        release.countDown(); holder.join()
    }

    @Test fun differentKeysRunTogether() {
        val both = CountDownLatch(2)
        val a = Thread { SingleFlight.run("k1") { both.countDown(); both.await() } }
        val b = Thread { SingleFlight.run("k2") { both.countDown(); both.await() } }
        a.start(); b.start(); a.join(5000); b.join(5000)
        assertEquals(0, both.count)
    }
}
