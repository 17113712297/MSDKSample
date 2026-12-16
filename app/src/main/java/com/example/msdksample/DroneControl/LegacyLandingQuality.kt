package com.example.msdksample

import kotlin.math.abs
import kotlin.math.hypot

/** 仅用于旧板：重复ID的全部实例均排除，仍可使用其他唯一的已配置码。 */
object LegacyMarkerSelection {
    fun duplicateIds(ids: IntArray): Set<Int> = ids.filter { it in LegacyMarkerLandingConfig.markers }
        .groupingBy { it }.eachCount().filterValues { it > 1 }.keys

    fun uniqueIndices(ids: IntArray): List<Int> {
        val duplicates = duplicateIds(ids)
        return ids.indices.filter { ids[it] in LegacyMarkerLandingConfig.markers && ids[it] !in duplicates }
    }
}

/** 参考位姿不产生控制测量；短暂丢码可保留，但不能跨会话或超过原1秒连续性窗口。 */
class LegacyPoseHistory {
    data class Entry(val sessionId: Long, val timestamp: Long,
        val x: Double, val y: Double, val depth: Double, val yaw: Double)
    private var entry: Entry? = null

    fun reset() { entry = null }

    fun record(sessionId: Long, timestamp: Long, x: Double, y: Double, depth: Double, yaw: Double) {
        if (sessionId <= 0L || timestamp <= 0L || !listOf(x,y,depth,yaw).all { it.isFinite() } || depth <= 0.05) return
        val previous = entry
        if (previous != null && sessionId < previous.sessionId) return
        if (previous?.sessionId == sessionId && timestamp <= previous.timestamp) return
        entry = Entry(sessionId,timestamp,x,y,depth,yaw)
    }

    fun recent(sessionId: Long?, timestamp: Long): Entry? = entry?.takeIf {
        it.sessionId == sessionId && timestamp >= it.timestamp &&
            timestamp - it.timestamp <= LandingVisionPolicy.MAX_FRAME_GAP_MS
    }
}

/** 按轴加速度平滑可能越出圆形合速度限幅，旧板发指令前再次检查合量。 */
object LegacyControlLimits {
    fun horizontal(pitch: Double, roll: Double, cap: Double): Pair<Double, Double> {
        if (!pitch.isFinite() || !roll.isFinite() || !cap.isFinite() || cap <= 0.0) return 0.0 to 0.0
        val speed = hypot(pitch, roll)
        return if (speed > cap) pitch * (cap / speed) to roll * (cap / speed) else pitch to roll
    }
}

/** 仅旧机巢降落使用；定位可用于低速纠偏，不代表已经允许最终交接。 */
data class LegacyPoseQuality(
    val markerIds: List<Int>, val rmsErrorPx: Double, val maxCornerErrorPx: Double,
    val totalAreaPx: Double
) {
    val correctionReady: Boolean get() = markerIds.size >= LegacyMarkerLandingConfig.MIN_VISIBLE_MARKERS &&
        markerIds.distinct().size == markerIds.size && markerIds.all { it in LegacyMarkerLandingConfig.jointMarkers } &&
        rmsErrorPx.isFinite() && rmsErrorPx in 0.0..LegacyMarkerLandingConfig.COARSE_MAX_RMS_ERROR_PX &&
        maxCornerErrorPx.isFinite() && maxCornerErrorPx in 0.0..LegacyMarkerLandingConfig.COARSE_MAX_CORNER_ERROR_PX &&
        totalAreaPx.isFinite() && totalAreaPx > 0.0

    val handoffReady: Boolean get() = correctionReady &&
        rmsErrorPx <= LegacyMarkerLandingConfig.MAX_RMS_ERROR_PX &&
        maxCornerErrorPx <= LegacyMarkerLandingConfig.MAX_CORNER_ERROR_PX &&
        totalAreaPx >= LegacyMarkerLandingConfig.MIN_HANDOFF_AREA_PX

    val horizontalSpeedCap: Double get() = when {
        !correctionReady -> 0.0
        markerIds.size == 1 -> 0.06
        !handoffReady -> 0.08
        else -> 0.15
    }

    val yawRateCap: Double get() = when {
        !correctionReady -> 0.0
        markerIds.size == 1 -> 10.0
        !handoffReady -> 12.0
        else -> 20.0
    }
}

/** 旧板仍以 30 秒无明显收敛为超时；持续收敛时最多允许 60 秒。 */
class LegacyAlignmentProgress {
    private var startedAt = -1L
    private var progressedAt = -1L
    private var bestScore = Double.POSITIVE_INFINITY

    fun reset() { startedAt = -1L; progressedAt = -1L; bestScore = Double.POSITIVE_INFINITY }

    fun start(now: Long) { startedAt = now; progressedAt = now; bestScore = Double.POSITIVE_INFINITY }

    fun expired(now: Long): Boolean = startedAt >= 0L && now >= startedAt &&
        (now - startedAt >= LegacyHoverLandingPolicy.MAX_ALIGNMENT_MS ||
            now - progressedAt >= LegacyHoverLandingPolicy.ALIGNMENT_TIMEOUT_MS)

    fun timedOut(now: Long, radialM: Double, yawDeg: Double): Boolean {
        if (startedAt < 0L) start(now)
        val score = radialM + abs(yawDeg) * 0.005 // 4° 航向改善等效为 2 cm 收敛。
        if (score.isFinite() && score >= 0.0 && bestScore - score >= 0.02) {
            bestScore = score; progressedAt = now
        }
        return expired(now)
    }
}
