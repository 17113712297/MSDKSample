package com.example.msdksample

/** 采点会话只随机载回执切换；发出结束请求时保留活动状态和操作入口。 */
class CollectSessionState {
    enum class Phase { IDLE, RUNNING, MAP_2D_DONE, PIXEL_DONE }

    companion object { const val STOP_TIMEOUT_MS = 10_000L }

    @Volatile var phase: Phase = Phase.IDLE
        private set
    @Volatile private var stopRequestedAt: Long? = null
    val isCollecting: Boolean get() = phase != Phase.IDLE
    val stopPending: Boolean get() = stopRequestedAt != null

    var generating: Phase? = null
        private set
    val canFinish: Boolean get() = isCollecting && generating == null && !stopPending
    val canGeneratePixels: Boolean get() = generating == null && !stopPending &&
        (phase == Phase.MAP_2D_DONE || phase == Phase.PIXEL_DONE)

    fun acceptStart() {
        if (!isCollecting) phase = Phase.RUNNING
    }

    fun invalidateGenerated() {
        if (isCollecting && !stopPending) {
            generating = null
            phase = Phase.RUNNING
        }
    }

    fun beginGeneration(next: Phase): Boolean {
        if (!isCollecting || stopPending || generating != null) return false
        phase = when (next) {
            Phase.MAP_2D_DONE -> Phase.RUNNING
            Phase.PIXEL_DONE -> if (canGeneratePixels) Phase.MAP_2D_DONE else return false
            else -> return false
        }
        generating = next
        return true
    }

    fun failGeneration() { generating = null }

    fun acceptGenerated(next: Phase): Boolean {
        if (generating != next) return false
        generating = null
        phase = next
        return true
    }

    fun requestStop(now: Long, allowIncomplete: Boolean = false): Boolean {
        if (!canFinish || (phase != Phase.PIXEL_DONE && !allowIncomplete)) return false
        stopRequestedAt = now
        return true
    }

    fun acknowledgeStop(success: Boolean) {
        stopRequestedAt = null
        if (success) {
            generating = null
            phase = Phase.IDLE
        }
    }

    /** 未收到回执时允许重试，不能把远端未确认结束的会话当成空闲。 */
    fun expireStop(now: Long): Boolean {
        val requestedAt = stopRequestedAt ?: return false
        if (now < requestedAt || now - requestedAt < STOP_TIMEOUT_MS) return false
        stopRequestedAt = null
        return true
    }
}
