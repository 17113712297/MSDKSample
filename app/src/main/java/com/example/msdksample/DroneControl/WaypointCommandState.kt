package com.example.msdksample

/** No wire sequence exists: a sent timeout stays locked until its matching ACK arrives. */
class WaypointCommandState {
    companion object { const val TIMEOUT_MS = 10_000L }
    enum class Phase { IDLE, PREPARING, WAITING, UNCONFIRMED }
    enum class Result { NONE, RECORDED, SAVED, CLEARED, FAILED, PREPARE_FAILED, UNCONFIRMED }
    var phase = Phase.IDLE
        private set
    var result = Result.NONE
        private set
    var command = 0
        private set
    var lateAck = false
        private set
    val blocked: Boolean get() = phase != Phase.IDLE
    val canFinish: Boolean get() = !blocked
    private var generation = 0L
    private var startedAt = 0L

    fun begin(cmd: Int, now: Long): Long? {
        require(cmd in 0x41..0x43)
        if (blocked) return null
        command = cmd
        result = Result.NONE
        lateAck = false
        phase = Phase.PREPARING
        startedAt = now
        return ++generation
    }

    /** 不等待上一条回执，直接接管当前指令（航点互斥锁已被移除）。 */
    fun beginAfterRelease(cmd: Int, now: Long): Long? {
        require(cmd in 0x41..0x43)
        command = cmd
        result = Result.NONE
        lateAck = false
        phase = Phase.PREPARING
        startedAt = now
        return ++generation
    }

    fun markSent(token: Long, now: Long): Boolean {
        if (token != generation || phase != Phase.PREPARING) return false
        phase = Phase.WAITING
        startedAt = now
        return true
    }

    fun cancelPreparation(token: Long): Boolean {
        if (token != generation || phase != Phase.PREPARING) return false
        phase = Phase.IDLE
        result = Result.PREPARE_FAILED
        return true
    }

    fun expire(now: Long): Boolean {
        if (phase != Phase.PREPARING && phase != Phase.WAITING) return false
        if (now < startedAt || now - startedAt < TIMEOUT_MS) return false
        if (phase == Phase.PREPARING) {
            phase = Phase.IDLE
            result = Result.PREPARE_FAILED
        } else {
            phase = Phase.UNCONFIRMED
            result = Result.UNCONFIRMED
        }
        return true
    }

    fun onAck(cmd: Int, success: Boolean): Boolean {
        if (cmd != command || (phase != Phase.WAITING && phase != Phase.UNCONFIRMED)) return false
        lateAck = phase == Phase.UNCONFIRMED
        phase = Phase.IDLE
        result = if (!success) Result.FAILED else when (cmd) {
            0x41 -> Result.RECORDED
            0x42 -> Result.SAVED
            else -> Result.CLEARED
        }
        return true
    }
}
