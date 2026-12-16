package com.example.msdksample

enum class LandingDockType(val label: String) {
    NEW_DUAL("新版双码"), LEGACY_MULTI("旧版多尺寸码")
}

/** 一次降落的类型锁。跟踪缓存重置不影响它，只有下一次获准启动任务才能 begin。 */
class LandingDockSession {
    companion object {
        const val REQUIRED_FRAMES = 10
        const val MIN_CONFIRM_MS = 500L
        const val MAX_FRAME_GAP_MS = LandingVisionPolicy.MAX_FRAME_GAP_MS
        fun requiredFrames(type: LandingDockType?): Int = if (type == LandingDockType.LEGACY_MULTI) 1 else REQUIRED_FRAMES
    }

    private var generation = 0L
    private var active = false
    private var locked: LandingDockType? = null
    private var candidate: LandingDockType? = null
    private var count = 0
    private var firstTime = 0L
    private var lastTime = 0L
    private var peakFrames = 0
    private var resetCount = 0
    private var lastResetReason = "尚未开始"

    data class ConfirmationStatus(val candidate: LandingDockType?, val locked: LandingDockType?,
        val frames: Int, val peakFrames: Int, val spanMs: Long,
        val resetCount: Int, val lastResetReason: String)

    @Synchronized fun confirmationStatus(): ConfirmationStatus = ConfirmationStatus(candidate, locked,
        count, peakFrames, if (count > 0) lastTime - firstTime else 0L, resetCount, lastResetReason)

    private fun noteCandidateReset(reason: String) {
        if (count > 0) resetCount++
        peakFrames = maxOf(peakFrames, count)
        lastResetReason = reason
    }

    @Synchronized fun begin(): Long {
        check(!active) { "当前降落任务尚未结束，禁止重选机巢类型" }
        generation++
        active = true
        locked = null
        clearCandidate()
        peakFrames = 0; resetCount = 0; lastResetReason = "新任务开始"
        return generation
    }

    // 中止即停止接收；保留类型供诊断。控制器确认释放后才允许 begin 新任务。
    @Synchronized fun freeze() { active = false; clearCandidate() }
    @Synchronized fun activeId(): Long? = generation.takeIf { active }
    @Synchronized fun lockedType(): LandingDockType? = locked
    @Synchronized fun accepts(id: Long?, type: LandingDockType): Boolean =
        active && id == generation && locked == type

    /** 两类同时有效属于歧义；重复/过期帧不能累计确认。锁定后永不改型。 */
    @Synchronized fun observe(id: Long, newValid: Boolean, legacyValid: Boolean, time: Long): LandingDockType? {
        if (!active || id != generation) return null
        locked?.let { return it }
        val type = when {
            newValid && !legacyValid -> LandingDockType.NEW_DUAL
            legacyValid && !newValid -> LandingDockType.LEGACY_MULTI
            else -> { clearCandidate(if (newValid && legacyValid) "新旧机巢同时有效" else "本帧无有效位姿"); return null }
        }
        if (time <= 0L || (lastTime > 0L && time <= lastTime)) return null
        if (candidate != type || time - lastTime > MAX_FRAME_GAP_MS) {
            noteCandidateReset(if (candidate != type) "候选类型变化" else "帧间隔超过 ${MAX_FRAME_GAP_MS}ms")
            candidate = type
            count = 0
            firstTime = time
        }
        lastTime = time
        count++
        peakFrames = maxOf(peakFrames, count)
        if (type == LandingDockType.LEGACY_MULTI ||
            (count >= REQUIRED_FRAMES && time - firstTime >= MIN_CONFIRM_MS)) locked = type
        return locked
    }

    private fun clearCandidate(reason: String = "任务/跟踪缓存重置") {
        noteCandidateReset(reason)
        candidate = null; count = 0; firstTime = 0L; lastTime = 0L
    }
}

data class LandingVisionResult(
    val dockType: LandingDockType,
    val targetId: Int,
    val errX: Double,
    val errY: Double,
    val depthZ: Double,
    val yawDeg: Double,
    val timestamp: Long,
    val sessionId: Long?,
    val legacyQuality: LegacyPoseQuality? = null
)
