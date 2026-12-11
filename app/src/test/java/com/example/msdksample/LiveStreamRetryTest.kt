package com.example.msdksample

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStreamRetryTest {
    @Test fun failuresKeepRetryingAfterTheBackoffReachesItsLimit() {
        val clock = TestQueue()
        lateinit var retry: LiveStreamRetry
        retry = clock.createRetry { retry.afterFailure() }

        retry.afterFailure()
        repeat(20) { clock.runNext() }

        assertEquals(listOf(3_000L, 6_000L, 12_000L) + List(17) { 15_000L }, clock.delays)
        assertEquals(1, clock.pending.size)
    }

    @Test fun networkRecoveryMovesTheCheckForwardWithoutAddingDuplicates() {
        val clock = TestQueue()
        var checks = 0
        val retry = clock.createRetry { checks += 1 }

        retry.afterFailure()
        retry.resetBackoff()
        repeat(5) { retry.schedule() }
        retry.schedule(5_000)
        assertEquals(1, clock.pending.size)
        clock.runNext()

        assertEquals(listOf(0L), clock.delays)
        assertEquals(1, checks)
        retry.afterFailure()
        clock.runNext()
        assertEquals(listOf(0L, 3_000L), clock.delays)
    }

    @Test fun cancellingRemovesThePendingRetry() {
        val clock = TestQueue()
        val retry = clock.createRetry { error("Cancelled retry ran") }

        retry.afterFailure()
        retry.cancel()

        assertTrue(clock.pending.isEmpty())
    }

    private class TestQueue {
        private var now = 0L
        val pending = mutableMapOf<Runnable, Long>()
        val delays = mutableListOf<Long>()

        fun createRetry(check: () -> Unit) = LiveStreamRetry(
            { now },
            { task, delay -> pending[task] = now + delay },
            { task -> pending.remove(task) },
            check
        )

        fun runNext() {
            val task = pending.keys.single()
            val deadline = pending.remove(task)!!
            delays += deadline - now
            now = deadline
            task.run()
        }
    }
}
