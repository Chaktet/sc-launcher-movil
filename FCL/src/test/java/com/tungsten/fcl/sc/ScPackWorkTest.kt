package com.tungsten.fcl.sc

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ScPackWorkTest {
    @Test fun cancelDuringPrefetchDoesNotRestartTheCancelledAction() {
        for (action in listOf("play", "repair")) {
            val work = ScPackWork<String>()
            var notices = 0
            assertTrue(work.beginPrefetch())
            assertFalse(work.locked())
            assertFalse(work.cancel()) // nothing requested yet
            assertFalse(work.request(action) { notices++ })
            assertTrue(work.locked())
            assertTrue(work.cancel())
            assertFalse(work.cancel())
            assertFalse(work.request("play") { fail() })
            assertFalse(work.beginPrefetch())
            assertNull(work.finishPrefetch { notices++ })
            assertEquals(2, notices)
            assertFalse(work.locked())
            assertTrue(work.request("retry") { fail() })
            assertFalse(work.cancelled)
            work.finish()
        }
    }

    @Test fun firstActionWinsAndRepairNeverStartsTheGame() {
        val work = ScPackWork<String>()
        repeat(4) { n ->
            val action = if (n % 2 == 0) "repair" else "play"
            var waiting = 0
            assertTrue(work.beginPrefetch())
            assertFalse(work.request(action) { waiting++ })
            assertFalse(work.request(if (action == "play") "repair" else "play") { fail() })
            assertEquals(1, waiting)
            assertEquals(action, work.finishPrefetch { fail() })
            assertFalse(work.background)
            assertTrue(work.locked())
            assertFalse(work.beginPrefetch())
            assertFalse(work.request(action) { fail() })
            work.finish()
        }
    }

    @Test fun staleNetworkOrProfileStopsOnlyThePrefetch() {
        for (changed in listOf("network", "profile")) {
            var wifi = true
            var profile = "lite"
            var checks = 0
            val guard = ScPrefetchGuard { checks++; wifi && profile == "lite" }
            val work = ScPackWork<String>()
            assertTrue(work.beginPrefetch())
            assertFalse(guard.stop(0))
            repeat(500) { assertFalse(guard.stop(it.toLong())) }
            assertEquals(1, checks)
            if (changed == "network") wifi = false else profile = "pro"
            assertFalse(work.request("play") {})
            assertTrue(guard.stop(1_000_000_000))
            assertEquals(2, checks)
            wifi = true
            profile = "lite"
            assertTrue(guard.stop(2_000_000_000))
            assertFalse(work.cancelled)
            assertEquals("play", work.finishPrefetch { fail() })
            work.finish()
            assertFalse(ScPrefetchGuard { true }.stop())
        }
    }

    @Test fun changedConditionsAreCheckedBeforeStartingAnotherDownload() {
        var ok = true
        val guard = ScPrefetchGuard { ok }
        assertFalse(guard.stop(0))
        ok = false
        assertTrue(guard.stop(1, force = true))
        assertTrue(guard.stop(2))
    }

    @Test fun endOfWorkerAndUiRequestRaceOwnExactlyOneSlot() {
        val threads = Executors.newFixedThreadPool(2)
        try {
            val work = ScPackWork<String>()
            repeat(500) {
                assertTrue(work.beginPrefetch())
                val start = CountDownLatch(1)
                val finish = threads.submit<String?> { start.await(); work.finishPrefetch { fail() } }
                val submit = threads.submit<Boolean> { start.await(); work.request("play") {} }
                start.countDown()
                val owner = finish.get(5, TimeUnit.SECONDS)
                assertEquals(owner == null, submit.get(5, TimeUnit.SECONDS))
                assertTrue(work.locked())
                assertFalse(work.background)
                assertTrue(work.cancel())
                work.finish()
                assertFalse(work.locked())
            }
        } finally {
            threads.shutdownNow()
            assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
