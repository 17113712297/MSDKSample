package com.example.msdksample

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class LandingTraceSupportTest {
    @Test fun topicsDoNotSuppressEachOtherAndNewSessionStartsImmediately() {
        val limiter = LandingTraceLimiter()
        assertTrue(limiter.allow(1, "camera", 1000))
        assertTrue(limiter.allow(1, "control", 1000))
        assertFalse(limiter.allow(1, "camera", 1999))
        assertTrue(limiter.allow(1, "camera", 2000))
        assertTrue(limiter.allow(2, "camera", 2001))
        assertTrue(limiter.allow(2, "control", 2001))
    }

    @Test fun backwardClockDoesNotReopenLoggingOrMoveTheLastAcceptedTime() {
        val limiter = LandingTraceLimiter()
        assertTrue(limiter.allow(1, "camera", 4000, 5000))
        assertFalse(limiter.allow(1, "camera", 3000, 5000))
        assertFalse(limiter.allow(1, "camera", 8999, 5000))
        assertTrue(limiter.allow(1, "camera", 9000, 5000))
    }

    @Test fun concurrentCallbacksOnlyEmitOneSnapshotPerTopicAndInterval() {
        val limiter = LandingTraceLimiter()
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val allowed = AtomicInteger()
        try {
            val tasks = (1..100).map {
                pool.submit { start.await(); if (limiter.allow(1, "camera", 1000)) allowed.incrementAndGet() }
            }
            start.countDown()
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, allowed.get())
            assertTrue(limiter.allow(1, "camera", 2000))
        } finally { pool.shutdownNow() }
    }

    @Test fun staleTaskEventsCannotChangeNewTaskCountsOrQueueBaseline() {
        val flow = LandingFrameFlow()
        flow.begin(1)
        flow.note(1, LandingFrameEvent.CALLBACK, 1000, 1920, 1080, droppedTotal = 10)
        flow.begin(2)
        flow.note(1, LandingFrameEvent.WORKER_DONE, 2000, droppedTotal = 50, detail = "旧任务")
        val snapshot = flow.snapshot()
        assertEquals(2L, snapshot.sessionId)
        assertTrue(snapshot.counts.values.all { it == 0L })
        assertEquals(0L, snapshot.queueDrops)
        assertEquals("", snapshot.lastDetail)
    }

    @Test fun frameFlowKeepsDimensionsDropDeltaAndMaximumQueueAge() {
        val flow = LandingFrameFlow()
        flow.begin(7)
        flow.note(7, LandingFrameEvent.CALLBACK, 1000, 1920, 1080, droppedTotal = 20)
        flow.note(7, LandingFrameEvent.WORKER_START, 1200, queueAgeMs = 200, droppedTotal = 23)
        flow.note(7, LandingFrameEvent.WORKER_DONE, 1250, queueAgeMs = 250)
        flow.note(7, LandingFrameEvent.WORKER_SKIPPED, 1300, queueAgeMs = -1, detail = "过期帧")
        val snapshot = flow.snapshot()
        assertEquals(1920, snapshot.width)
        assertEquals(1080, snapshot.height)
        assertEquals(1000L, snapshot.lastCallbackMs)
        assertEquals(1250L, snapshot.lastWorkerMs)
        assertEquals(3L, snapshot.queueDrops)
        assertEquals(250L, snapshot.maxQueueAgeMs)
        assertEquals("过期帧", snapshot.lastDetail)
    }

    @Test fun snapshotsAreDetachedFromSubsequentWritesAndSessionResets() {
        val flow = LandingFrameFlow()
        flow.begin(1)
        flow.note(1, LandingFrameEvent.CALLBACK, 1)
        val before = flow.snapshot()
        flow.note(1, LandingFrameEvent.CALLBACK, 2)
        flow.begin(2)
        assertEquals(1L, before.counts[LandingFrameEvent.CALLBACK])
        assertEquals(0L, flow.snapshot().counts[LandingFrameEvent.CALLBACK])
    }

    @Test fun concurrentCameraAndWorkerEventsDoNotLoseCounters() {
        val flow = LandingFrameFlow()
        flow.begin(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..4).map {
                pool.submit { repeat(500) { flow.note(1, LandingFrameEvent.CALLBACK, 1000) } }
            }
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(2000L, flow.snapshot().counts[LandingFrameEvent.CALLBACK])
        } finally { pool.shutdownNow() }
    }

    @Test fun frameErrorDetailsAreBounded() {
        val flow = LandingFrameFlow()
        flow.begin(1)
        flow.note(1, LandingFrameEvent.WORKER_ERROR, 1, detail = "错".repeat(10000))
        assertEquals(200, flow.snapshot().lastDetail.length)
    }

    @Test fun lumaRecognizesBlackAndUnsignedBrightPixels() {
        val black = LandingLumaStats.sample(ByteArray(1000), 0, 1000)!!
        assertEquals(256, black.samples)
        assertEquals(256, black.darkSamples)
        assertEquals(0, black.brightSamples)
        val bright = LandingLumaStats.sample(ByteArray(100) { 255.toByte() }, 0, 100)!!
        assertEquals(255, bright.minY)
        assertEquals(255, bright.maxY)
        assertEquals(255.0, bright.meanY, 0.0)
        assertEquals(100, bright.brightSamples)
        assertEquals(0, bright.darkSamples)
    }

    @Test fun lumaRespectsBufferOffsetAndDoesNotModifyPixels() {
        val bytes = byteArrayOf(0, 16, 128.toByte(), 235.toByte(), 255.toByte(), 0)
        val original = bytes.copyOf()
        val stats = LandingLumaStats.sample(bytes, 1, 4)!!
        assertEquals(4, stats.samples)
        assertEquals(158.5, stats.meanY, 0.0)
        assertEquals(1, stats.darkSamples)
        assertEquals(2, stats.brightSamples)
        assertArrayEquals(original, bytes)
    }

    @Test fun invalidOrOverflowingSampleRangesAreRejected() {
        val bytes = ByteArray(10)
        assertNull(LandingLumaStats.sample(bytes, -1, 10))
        assertNull(LandingLumaStats.sample(bytes, 0, 0))
        assertNull(LandingLumaStats.sample(bytes, 0, -1))
        assertNull(LandingLumaStats.sample(bytes, 5, 6))
        assertNull(LandingLumaStats.sample(bytes, Int.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test fun lumaSamplingRemainsBoundedForLargeFrames() {
        val stats = LandingLumaStats.sample(ByteArray(1920 * 1080) { 128.toByte() }, 0, 1920 * 1080)!!
        assertEquals(256, stats.samples)
        assertEquals(128.0, stats.meanY, 0.0)
        assertEquals(0, stats.darkSamples)
        assertEquals(0, stats.brightSamples)
    }

    @Test fun watchdogSnapshotsDoNotDelayRetryOrStop() {
        val watchdog = LandingDescentWatchdog()
        assertEquals(LandingDescentWatchdog.Action.CONTINUE, watchdog.update(1000, 1.0))
        repeat(100) { watchdog.diagnostics(1001L + it, 1.0) }
        assertEquals(LandingDescentWatchdog.Action.CONTINUE, watchdog.update(10999, 1.0))
        assertEquals(LandingDescentWatchdog.Action.RETRY, watchdog.update(11000, 1.0))
        repeat(100) { watchdog.diagnostics(11001L + it, 1.0) }
        assertEquals(LandingDescentWatchdog.Action.STOP, watchdog.update(21000, 1.0))
    }
}
