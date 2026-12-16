package com.example.msdksample

/** 不同诊断主题分别限流；仅保存固定数量的时间戳，不参与任何飞行判定。 */
class LandingTraceLimiter {
    private var session = Long.MIN_VALUE
    private val lastTimes = linkedMapOf<String, Long>()

    @Synchronized fun allow(id: Long, topic: String, now: Long, intervalMs: Long = 1000L): Boolean {
        if (session != id) { session = id; lastTimes.clear() }
        val previous = lastTimes[topic]
        if (previous != null && (now < previous || now - previous < intervalMs)) return false
        if (topic !in lastTimes && lastTimes.size >= 64) lastTimes.remove(lastTimes.keys.first())
        lastTimes[topic] = now
        return true
    }
}

enum class LandingFrameEvent { CALLBACK, SUBMITTED, NOT_READY, INVALID_Y, WORKER_START, WRONG_SESSION, WORKER_SKIPPED, WORKER_DONE, WORKER_ERROR }

/** SDK 回调/识别线程只更新小型内存计数；飞控定时快照负责打印。 */
class LandingFrameFlow {
    data class Snapshot(val sessionId: Long, val counts: Map<LandingFrameEvent, Long>,
        val lastCallbackMs: Long, val lastWorkerMs: Long, val width: Int, val height: Int,
        val queueDrops: Long, val maxQueueAgeMs: Long, val lastDetail: String)

    private var sessionId = Long.MIN_VALUE
    private val counts = LongArray(LandingFrameEvent.entries.size)
    private var lastCallbackMs = 0L
    private var lastWorkerMs = 0L
    private var width = 0
    private var height = 0
    private var queueBaseline = -1L
    private var queueTotal = -1L
    private var maxQueueAgeMs = 0L
    private var lastDetail = ""

    @Synchronized fun begin(id: Long) {
        sessionId = id; counts.fill(0L); lastCallbackMs = 0L; lastWorkerMs = 0L
        width = 0; height = 0; queueBaseline = -1L; queueTotal = -1L
        maxQueueAgeMs = 0L; lastDetail = ""
    }

    @Synchronized fun note(id: Long, event: LandingFrameEvent, now: Long,
        frameWidth: Int = 0, frameHeight: Int = 0, queueAgeMs: Long = 0L,
        droppedTotal: Long = -1L, detail: String = "") {
        if (id != sessionId) return
        counts[event.ordinal]++
        if (event == LandingFrameEvent.CALLBACK) {
            lastCallbackMs = now; width = frameWidth; height = frameHeight
        }
        if (event == LandingFrameEvent.WORKER_START || event == LandingFrameEvent.WORKER_DONE)
            lastWorkerMs = now
        maxQueueAgeMs = maxOf(maxQueueAgeMs, queueAgeMs.coerceAtLeast(0L))
        if (droppedTotal >= 0L) {
            if (queueBaseline < 0L) queueBaseline = droppedTotal
            queueTotal = droppedTotal
        }
        if (detail.isNotBlank()) lastDetail = detail.take(200)
    }

    @Synchronized fun snapshot(): Snapshot = Snapshot(sessionId,
        LandingFrameEvent.entries.associateWith { counts[it.ordinal] }, lastCallbackMs, lastWorkerMs,
        width, height, if (queueBaseline >= 0L) (queueTotal - queueBaseline).coerceAtLeast(0L) else 0L,
        maxQueueAgeMs, lastDetail)
}

/** 每次只均匀采样最多 256 个 Y 值，辨别黑帧/过曝，不修改像素、不参与识别拒绝。 */
data class LandingLumaStats(val samples: Int, val minY: Int, val maxY: Int, val meanY: Double,
    val darkSamples: Int, val brightSamples: Int) {
    companion object {
        fun sample(data: ByteArray, offset: Int, length: Int): LandingLumaStats? {
            if (offset < 0 || length <= 0 || offset.toLong() + length > data.size) return null
            val count = minOf(256, length)
            var low = 255; var high = 0; var sum = 0L; var dark = 0; var bright = 0
            repeat(count) { i ->
                val index = offset + (i.toLong() * length / count).toInt()
                val value = data[index].toInt() and 0xFF
                low = minOf(low, value); high = maxOf(high, value); sum += value
                if (value <= 16) dark++
                if (value >= 235) bright++
            }
            return LandingLumaStats(count, low, high, sum.toDouble() / count, dark, bright)
        }
    }
}
