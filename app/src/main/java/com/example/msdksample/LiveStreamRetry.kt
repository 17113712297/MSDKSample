package com.example.msdksample

internal class LiveStreamRetry(
    private val now: () -> Long,
    private val post: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val check: () -> Unit
) {
    private var nextDelay = INITIAL_DELAY_MS
    private var scheduledAt: Long? = null
    private val runnable = Runnable {
        scheduledAt = null
        check()
    }

    fun schedule(delay: Long = 0) {
        val deadline = now() + delay
        if (scheduledAt?.let { it <= deadline } == true) return
        cancel()
        scheduledAt = deadline
        post(runnable, delay)
    }

    fun afterFailure() {
        schedule(nextDelay)
        nextDelay = (nextDelay * 2).coerceAtMost(MAX_DELAY_MS)
    }

    fun resetBackoff() {
        nextDelay = INITIAL_DELAY_MS
    }

    fun cancel() {
        remove(runnable)
        scheduledAt = null
    }

    private companion object {
        const val INITIAL_DELAY_MS = 3_000L
        const val MAX_DELAY_MS = 15_000L
    }
}
