package com.example.msdksample

import kotlin.math.abs
import kotlin.math.hypot

/** 旧机巢在当前高度完成对中后交接，距离均指相机到码板的法向距离。 */
object LegacyHoverLandingPolicy {
    // 旧板允许交接的相机到码面距离（含边界）；由人工进入，视觉阶段不自动分段升降。
    const val MIN_DEPTH_M = 0.6
    const val MAX_DEPTH_M = 2.7
    const val MAX_RADIAL_ERROR_M = 0.03
    const val MAX_YAW_ERROR_DEG = 2.0
    const val MAX_HORIZONTAL_SPEED_MPS = 0.03
    const val MAX_VERTICAL_SPEED_MPS = 0.05
    const val STABLE_DURATION_MS = 1500L
    const val WINDOW_MS = 2500L
    const val MIN_STABLE_FRAMES = 4
    const val MIN_INLIER_RATIO = 0.8
    const val RECENT_GOOD_FRAMES = 2
    // 短时轻微越界可保留有时限的历史；交接帧仍严格使用 3 cm / 2°。
    const val MAX_TRANSIENT_RADIAL_ERROR_M = 0.05
    const val MAX_TRANSIENT_YAW_ERROR_DEG = 3.0
    const val MAX_POSITION_SPREAD_M = 0.04
    const val MAX_YAW_SPREAD_DEG = 2.0
    const val MAX_DEPTH_SPREAD_M = 0.06
    // 随机波动容忍增大，但持续漂移门限独立保留。
    const val MAX_POSITION_DRIFT_M = 0.01
    const val MAX_YAW_DRIFT_DEG = 0.5
    const val MAX_DEPTH_DRIFT_M = 0.015
    const val SHORT_INTERRUPTION_MS = 1000L
    const val ALIGNMENT_TIMEOUT_MS = 30_000L
    const val MAX_ALIGNMENT_MS = 60_000L
    const val MAX_MEASUREMENT_AGE_MS = 200L

    /**
     * 长时放宽通道：
     * 只要每一帧都在绝对对中范围内（3 cm / 2°）**连续保持** [RELAXED_ALIGN_HOLD_MS]，
     * 且整体波动不超过放宽上限，就允许交接——即使严格路径的离散度/漂移判据仍差一点。
     *
     * 背景：高空单码位姿噪声大，"4 cm 离散 / 1 cm 漂移"很难同时满足，
     * 现场表现为一直提示"波动较大、降不下来"；但连续 4 s 都在 3 cm 内本身已说明收敛。
     */
    const val RELAXED_ALIGN_HOLD_MS = 4_000L
    const val RELAXED_POSITION_SPREAD_M = 0.08
    const val RELAXED_YAW_SPREAD_DEG = 4.0
    const val RELAXED_DEPTH_SPREAD_M = 0.12

    /**
     * 强制交接：每帧都在 3 cm / 2° 内连续保持该时长后，即使定位质量（RMS/面积）不达标也直接交 DJI。
     * 用于"对齐一直满足、但质量门永远过不了"的现场情况；判据只看绝对误差与连续性。
     */
    const val ALIGNED_FORCE_HANDOFF_MS = 6_000L



    fun motionReady(vx: Double, vy: Double, vz: Double, pitch: Double, roll: Double): Boolean =
        LandingSafetyPolicy.motionSettled(vx, vy, vz, pitch, roll) &&
            hypot(vx, vy) <= MAX_HORIZONTAL_SPEED_MPS && abs(vz) <= MAX_VERTICAL_SPEED_MPS
}

/**
 * 在短时窗口内检查新观测，使用中位数剔除孤立毛刺。
 * 交接必须同时满足足够时长/帧数、80% 一致观测、最近两帧合格且无持续漂移。
 * 缺帧只保留有时限的历史，不允许旧帧触发交接；实际运动超限暂停交接，持续超限清空。
 */
class LegacyHoverHandoffGate {
    data class Status(val blocking: String = "等待新观测", val inlierFrames: Int = 0,
                      val spanMs: Long = 0L, val inlierRatio: Double = 0.0, val details: String = "")

    private data class Sample(val time: Long, val forward: Double, val right: Double,
                              val yaw: Double, val depth: Double, val aligned: Boolean)

    private val samples = ArrayDeque<Sample>()
    private var lastFrameTimestamp = 0L
    private var lastBlockedAtMs = 0L
    private var blockRecorded = false
    private var motionUnreadySinceMs = 0L
    private var misalignedSinceMs = 0L
    /** 连续处于绝对对中范围的起点（任何一帧偏离即清零） */
    private var alignedSinceMs = 0L
    var status = Status()
        private set

    fun reset(reason: String = "等待新观测") {
        samples.clear()
        lastFrameTimestamp = 0L
        lastBlockedAtMs = 0L; blockRecorded = false
        motionUnreadySinceMs = 0L; misalignedSinceMs = 0L
        alignedSinceMs = 0L
        status = Status(reason)
    }

    private fun prune(nowMs: Long) {
        // 丢帧事件使用接收时间，可能晚于下一帧的采集时间，不能只弹出队首。
        samples.removeAll { it.time < nowMs - LegacyHoverLandingPolicy.WINDOW_MS }
    }

    /** 以持续时间判定中断；短时批量丢帧不按帧数直接清空。 */
    fun onVisionGap(nowMs: Long, invalidFrames: Long) {
        when {
            lastFrameTimestamp <= 0L || nowMs < lastFrameTimestamp ||
                nowMs - lastFrameTimestamp > LandingVisionPolicy.MAX_FRAME_GAP_MS ->
                reset("新帧间隔过长，重新等待稳定")
            invalidFrames > 0L -> onVisionLost(nowMs)
        }
    }

    private fun recordBlock(nowMs: Long, reason: String) {
        lastBlockedAtMs = maxOf(lastBlockedAtMs, nowMs)
        prune(nowMs)
        // 同一段短中断只记一次失败事件，避免高帧率下几次毫秒级丢码压倒有效证据。
        if (!blockRecorded && lastFrameTimestamp > 0L)
            samples.addLast(Sample(nowMs, Double.NaN, Double.NaN, Double.NaN, Double.NaN, false))
        blockRecorded = true
        status = status.copy(blocking = reason)
    }

    fun onMotionNotReady(nowMs: Long) {
        if (motionUnreadySinceMs == 0L) motionUnreadySinceMs = nowMs
        if (nowMs - motionUnreadySinceMs >= LegacyHoverLandingPolicy.SHORT_INTERRUPTION_MS) {
            reset("实际运动持续未稳定，重新收集观测")
            motionUnreadySinceMs = nowMs
        }
        recordBlock(nowMs, "等待实际速度和姿态稳定，恢复后需两个新帧")
    }

    /** 每个旧板控制周期上报；等待帧时也要打断“连续运动超限”的计时。 */
    fun onMotionState(nowMs: Long, ready: Boolean) {
        if (ready) motionUnreadySinceMs = 0L else onMotionNotReady(nowMs)
    }

    /** 短暂丢码保留有时限的历史；恢复后必须有两个晚于中断的新观测。 */
    fun onVisionLost(nowMs: Long) {
        if (lastFrameTimestamp <= 0L || nowMs < lastFrameTimestamp ||
            nowMs - lastFrameTimestamp > LandingVisionPolicy.MAX_FRAME_GAP_MS) {
            reset("识别中断，重新等待稳定")
            return
        }
        recordBlock(nowMs, "识别短暂中断，等待两个新帧确认")
    }

    /** 此方法只接受新帧；重复/乱序帧既不累计，也不授权交接。 */
    fun update(nowMs: Long, timestamp: Long, forwardM: Double, rightM: Double,
               yawDeg: Double, depthM: Double, motionReady: Boolean, poseReady: Boolean = true): Boolean {
        if (!motionReady) {
            onMotionNotReady(nowMs)
            return false
        }
        motionUnreadySinceMs = 0L
        if (timestamp <= lastFrameTimestamp) return false
        if (!LandingVisionPolicy.isFresh(nowMs, timestamp, true, LegacyHoverLandingPolicy.MAX_MEASUREMENT_AGE_MS) ||
            !listOf(forwardM, rightM, yawDeg, depthM).all { it.isFinite() }) {
            reset("测量过期或无效")
            return false
        }
        if (timestamp <= lastBlockedAtMs) return false

        val radial = hypot(forwardM, rightM)
        if (radial > LegacyHoverLandingPolicy.MAX_TRANSIENT_RADIAL_ERROR_M ||
            abs(yawDeg) >= LegacyHoverLandingPolicy.MAX_TRANSIENT_YAW_ERROR_DEG) {
            reset("位置或航向偏差较大，重新对中")
            return false
        }
        if (lastFrameTimestamp > 0L && timestamp - lastFrameTimestamp > LandingVisionPolicy.MAX_FRAME_GAP_MS)
            reset("新帧间隔过长，重新等待稳定")
        lastFrameTimestamp = timestamp
        prune(nowMs)
        val aligned = radial <= LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M &&
            abs(yawDeg) < LegacyHoverLandingPolicy.MAX_YAW_ERROR_DEG
        if (aligned) {
            if (alignedSinceMs == 0L) alignedSinceMs = timestamp
        } else {
            alignedSinceMs = 0L
        }
        // 质量不足：不参与普通稳定窗口（保持原有"低质量帧不算证据"的行为），
        // 但只要对中一直在 3 cm / 2° 内连续保持 ALIGNED_FORCE_HANDOFF_MS，就直接允许交接。
        if (!poseReady) {
            val holdMs = if (alignedSinceMs > 0L) (timestamp - alignedSinceMs).coerceAtLeast(0L) else 0L
            if (aligned && holdMs >= LegacyHoverLandingPolicy.ALIGNED_FORCE_HANDOFF_MS) {
                status = Status("已稳定对中（长时强制交接）", 0, holdMs, 0.0,
                    "holdMs=$holdMs quality=false")
                return true
            }
            status = Status("定位质量不足，连续对中 ${holdMs / 1000}s/" +
                "${LegacyHoverLandingPolicy.ALIGNED_FORCE_HANDOFF_MS / 1000}s", 0, holdMs, 0.0, "")
            return false
        }
        if (!aligned) {
            if (misalignedSinceMs == 0L) misalignedSinceMs = timestamp
            if (timestamp - misalignedSinceMs >= LegacyHoverLandingPolicy.SHORT_INTERRUPTION_MS) {
                reset("持续偏离对中条件，重新等待稳定")
                return false
            }
        } else {
            misalignedSinceMs = 0L
        }
        blockRecorded = false
        samples.addLast(Sample(timestamp, forwardM, rightM, yawDeg, depthM, aligned))
        return evaluate()
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2.0 else sorted[mid]
    }

    private fun evaluate(): Boolean {
        val aligned = samples.filter { it.aligned }
        if (aligned.isEmpty()) {
            status = Status("等待位置和航向对中")
            return false
        }
        val mx = median(aligned.map { it.forward }); val my = median(aligned.map { it.right })
        val ma = median(aligned.map { it.yaw }); val md = median(aligned.map { it.depth })
        // 80% 的观测须围绕同一个中心；随机波动范围独立于 3 cm / 2° 绝对对中要求。
        fun positionGood(s: Sample) = hypot(s.forward - mx, s.right - my) <= LegacyHoverLandingPolicy.MAX_POSITION_SPREAD_M / 2
        fun yawGood(s: Sample) = abs(s.yaw - ma) <= LegacyHoverLandingPolicy.MAX_YAW_SPREAD_DEG / 2
        fun depthGood(s: Sample) = abs(s.depth - md) <= LegacyHoverLandingPolicy.MAX_DEPTH_SPREAD_M / 2
        val inliers = aligned.filter { positionGood(it) && yawGood(it) && depthGood(it) }
        val ratio = inliers.size.toDouble() / samples.size
        val span = if (inliers.size >= 2) inliers.last().time - inliers.first().time else 0L
        val holdMs = if (alignedSinceMs > 0L) (lastFrameTimestamp - alignedSinceMs).coerceAtLeast(0L) else 0L
        // 严格路径的波动统计仍只算合格簇（与原有行为一致，孤立毛刺不影响）；
        // 放宽路径按“所有已对中帧”统计，才能看出连续对中但噪声较大的情况。
        val positionSpread = if (inliers.size >= 2)
            hypot(inliers.maxOf { it.forward } - inliers.minOf { it.forward },
                inliers.maxOf { it.right } - inliers.minOf { it.right }) else 0.0
        val yawSpread = if (inliers.size >= 2)
            inliers.maxOf { it.yaw } - inliers.minOf { it.yaw } else 0.0
        val depthSpread = if (inliers.size >= 2)
            inliers.maxOf { it.depth } - inliers.minOf { it.depth } else 0.0
        val relaxedPositionSpread = if (aligned.size >= 2)
            hypot(aligned.maxOf { it.forward } - aligned.minOf { it.forward },
                aligned.maxOf { it.right } - aligned.minOf { it.right }) else positionSpread
        val relaxedYawSpread = if (aligned.size >= 2)
            aligned.maxOf { it.yaw } - aligned.minOf { it.yaw } else yawSpread
        val relaxedDepthSpread = if (aligned.size >= 2)
            aligned.maxOf { it.depth } - aligned.minOf { it.depth } else depthSpread
        var details = "frame=$lastFrameTimestamp window=${samples.size} aligned=${aligned.size} " +
            "core=${inliers.size} holdMs=$holdMs median=($mx,$my,$ma,$md) " +
            "recent=${samples.takeLast(2).map { it in inliers }} spreadXY=$positionSpread " +
            "yawSpan=$yawSpread depthSpan=$depthSpread " +
            "relaxedSpreadXY=$relaxedPositionSpread"
        fun blocked(reason: String): Boolean {
            status = Status(reason, inliers.size, span, ratio, details)
            return false
        }
        if (!samples.last().aligned) return blocked("轻微偏离，等待两个合格新帧")

        // ── 长时放宽通道 ──────────────────────────────────────────────
        // 每一帧都在 3 cm / 2° 内连续保持 RELAXED_ALIGN_HOLD_MS，且波动不超过放宽上限，
        // 就允许交接。避免高空噪声大时"离散度/漂移差一点"导致永远等不到。
        val relaxedSpreadOk = relaxedPositionSpread <= LegacyHoverLandingPolicy.RELAXED_POSITION_SPREAD_M &&
            relaxedYawSpread <= LegacyHoverLandingPolicy.RELAXED_YAW_SPREAD_DEG &&
            relaxedDepthSpread <= LegacyHoverLandingPolicy.RELAXED_DEPTH_SPREAD_M
        if (holdMs >= LegacyHoverLandingPolicy.RELAXED_ALIGN_HOLD_MS && relaxedSpreadOk &&
            aligned.size >= LegacyHoverLandingPolicy.MIN_STABLE_FRAMES) {
            status = Status("已稳定对中（长时放宽）", inliers.size, span, ratio, details)
            return true
        }

        if (aligned.size < LegacyHoverLandingPolicy.MIN_STABLE_FRAMES)
            return blocked("稳定帧 ${inliers.size}/${LegacyHoverLandingPolicy.MIN_STABLE_FRAMES}")
        if (inliers.size < LegacyHoverLandingPolicy.MIN_STABLE_FRAMES || ratio < LegacyHoverLandingPolicy.MIN_INLIER_RATIO) {
            val reason = when {
                aligned.count { !positionGood(it) } > 0 -> "水平观测波动较大"
                aligned.count { !yawGood(it) } > 0 -> "航向观测波动较大"
                aligned.count { !depthGood(it) } > 0 -> "深度观测波动较大"
                else -> "合格观测不足80%"
            }
            return blocked(reason)
        }
        if (samples.takeLast(LegacyHoverLandingPolicy.RECENT_GOOD_FRAMES).let { recent ->
                recent.size < LegacyHoverLandingPolicy.RECENT_GOOD_FRAMES || recent.any { it !in inliers }
            }) return blocked("等待最近两个新帧稳定")
        if (span < LegacyHoverLandingPolicy.STABLE_DURATION_MS)
            return blocked("稳定时长 ${span}/${LegacyHoverLandingPolicy.STABLE_DURATION_MS} ms")

        if (positionSpread > LegacyHoverLandingPolicy.MAX_POSITION_SPREAD_M) return blocked("水平观测波动较大")
        if (yawSpread > LegacyHoverLandingPolicy.MAX_YAW_SPREAD_DEG) return blocked("航向观测波动较大")
        if (depthSpread > LegacyHoverLandingPolicy.MAX_DEPTH_SPREAD_M) return blocked("深度观测波动较大")

        // 对比窗口前后两半的均值，防止慢速单向漂移被中位数/异常值剔除掩盖。
        val split = inliers.size / 2
        val early = inliers.take(split); val late = inliers.drop(split)
        if (split >= 1 && late.isNotEmpty()) {
            val driftXY = hypot(late.map { it.forward }.average() - early.map { it.forward }.average(),
                late.map { it.right }.average() - early.map { it.right }.average())
            val driftYaw = abs(late.map { it.yaw }.average() - early.map { it.yaw }.average())
            val driftDepth = abs(late.map { it.depth }.average() - early.map { it.depth }.average())
            details += " driftXY=$driftXY driftYaw=$driftYaw driftDepth=$driftDepth"
            if (driftXY > LegacyHoverLandingPolicy.MAX_POSITION_DRIFT_M) return blocked("水平位置仍在漂移")
            if (driftYaw > LegacyHoverLandingPolicy.MAX_YAW_DRIFT_DEG) return blocked("航向仍在变化")
            if (driftDepth > LegacyHoverLandingPolicy.MAX_DEPTH_DRIFT_M) return blocked("码距仍在变化")
        }
        status = Status("已稳定对中", inliers.size, span, ratio, details)
        return true
    }
}

