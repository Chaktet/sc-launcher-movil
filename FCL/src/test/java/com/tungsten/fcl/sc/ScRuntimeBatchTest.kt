package com.tungsten.fcl.sc

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ScRuntimeBatchTest {
    @Test fun earlyFailureDoesNotUnlockOverlappingInstalls() {
        val first = IOException("storage")
        val attempt = ScRuntimeBatch(3)
        assertFalse(attempt.finished(first))
        assertFalse(attempt.finished(IOException("secondary")))
        assertTrue(attempt.finished(null))
        assertSame(first, attempt.failure)
        assertFalse(attempt.showDetail(500))
    }

    @Test fun oneRetryForEachRemainingSubset() {
        for (mask in 1..31) {
            val workers = (0..4).toList()
            val ready = mutableSetOf<Int>()
            val attempt = ScRuntimeBatch(workers.size)
            for (id in workers) {
                val error = if (mask and (1 shl id) != 0) IOException() else null
                if (error == null) ready += id
                assertEquals(id == 4, attempt.finished(error))
            }
            assertTrue(attempt.failure is IOException)
            val missing = workers - ready
            assertEquals(Integer.bitCount(mask), missing.size)
            val retry = ScRuntimeBatch(missing.size)
            missing.forEachIndexed { index, id ->
                assertTrue(ready.add(id))
                assertEquals(index == missing.lastIndex, retry.finished(null))
            }
            assertNull(retry.failure)
            assertEquals(workers.toSet(), ready)
        }
    }

    @Test fun detailRateIsSharedAcrossWorkersAndEndsWithLastCompletion() {
        val attempt = ScRuntimeBatch(5)
        assertEquals(10, (0L..999L).sumOf { ms -> (0..4).count { attempt.showDetail(ms) } })
        repeat(4) { assertFalse(attempt.finished(null)) }
        assertTrue(attempt.finished(null))
        assertFalse(attempt.showDetail(4000))
        assertNull(attempt.failure)
    }

    @Test(expected = IllegalStateException::class)
    fun repeatedCompletionCannotEndTheBatchTwice() {
        val attempt = ScRuntimeBatch(1)
        attempt.finished(null)
        attempt.finished(null)
    }
}
