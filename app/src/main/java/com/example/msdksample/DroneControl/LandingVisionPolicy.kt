package com.example.msdksample

/** 无 Android 依赖，便于回归测试失帧和交接条件。所有时间均为单调时钟。 */
object LandingVisionPolicy {
    // 帧间连续性用于累计证据，控制指令另按 200 ms 的测量新鲜度检查。
    const val MAX_FRAME_GAP_MS = 1000L

    /** 旧板已经过类型锁定的十帧确认，直接开始纠偏；新版保留原有跟踪预热。 */
    fun canStartAlignment(lockedType: LandingDockType?, frameCount: Int, required: Int): Boolean =
        lockedType != null && frameCount > 0 &&
            (lockedType == LandingDockType.LEGACY_MULTI || frameCount >= required)

    fun nextStableFrameCount(count: Int, previousTimestamp: Long, timestamp: Long, required: Int): Int {
        if (timestamp <= 0L || timestamp <= previousTimestamp) return count
        val consecutive = previousTimestamp > 0L && timestamp - previousTimestamp <= MAX_FRAME_GAP_MS
        return if (consecutive) (count + 1).coerceAtMost(required) else 1
    }

    fun isFresh(now: Long, timestamp: Long, valid: Boolean, maxAgeMs: Long): Boolean =
        valid && timestamp > 0L && now >= timestamp && now - timestamp <= maxAgeMs

    fun canHandoff(depth: Double, handoffDepth: Double, radialError: Double,
                   yawError: Double, stable: Boolean, limits: DescentLimits): Boolean =
        stable && depth.isFinite() && depth > 0.05 && depth <= handoffDepth &&
            radialError.isFinite() && radialError <= limits.handoffRadialM &&
            yawError.isFinite() && kotlin.math.abs(yawError) < limits.handoffYawDeg
}
