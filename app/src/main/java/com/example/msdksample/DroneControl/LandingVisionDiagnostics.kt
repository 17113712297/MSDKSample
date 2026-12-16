package com.example.msdksample

/** 仅供日志和界面显示，不作为有效定位结果或控制依据。 */
data class LandingVisionDiagnostic(
    val sessionId: Long?, val frame: Long, val reason: String,
    val capturedAt: Long, val startedAt: Long, val finishedAt: Long,
    val sourceWidth: Int, val sourceHeight: Int, val detectionWidth: Int, val detectionHeight: Int,
    val newIds: List<Int>, val legacyIds: List<Int>, val usableLegacyIds: List<Int>,
    val newPoseValid: Boolean, val legacyPoseValid: Boolean,
    val newDetectionMs: Long, val legacyDetectionMs: Long, val jointMs: Long,
    val jointDetails: String, val confirmation: LandingDockSession.ConfirmationStatus,
    val cornerRejects: List<String> = emptyList(), val newRejectedCandidates: Int = 0,
    val legacyRejectedCandidates: Int = 0, val poseDetails: String = "", val lumaDetails: String = ""
) {
    val processingMs: Long get() = (finishedAt - startedAt).coerceAtLeast(0L)
    val frameAgeMs: Long get() = (finishedAt - capturedAt).coerceAtLeast(0L)
    val queueMs: Long get() = (startedAt - capturedAt).coerceAtLeast(0L)
    val anchorCount: Int get() = usableLegacyIds.count { it in LegacyMarkerLandingConfig.anchorIds }

    fun summary(): String = buildString {
        append(reason)
        append("｜确认 ").append(confirmation.frames).append('/').append(LandingDockSession.requiredFrames(confirmation.locked ?: confirmation.candidate))
        append("(最高").append(confirmation.peakFrames).append(')')
        if (confirmation.locked == LandingDockType.LEGACY_MULTI || legacyPoseValid || usableLegacyIds.isNotEmpty()) {
            append("｜可用旧码 ").append(usableLegacyIds.size).append('/').append(LegacyMarkerLandingConfig.MIN_VISIBLE_MARKERS)
            append("｜大码 ").append(anchorCount).append("（非必需）")
        } else append("｜大码 ").append(anchorCount).append("/3")
        append("｜旧ID ").append(if (legacyIds.isEmpty()) "无" else legacyIds.joinToString(","))
        append("｜耗时 ").append(processingMs).append("/帧龄 ").append(frameAgeMs).append(" ms")
    }

    fun details(): String = "LANDING_VISION session=$sessionId frame=$frame reason=$reason " +
        "input=${sourceWidth}x$sourceHeight detect=${detectionWidth}x$detectionHeight " +
        "queueMs=$queueMs processMs=$processingMs ageMs=$frameAgeMs " +
        "newMs=$newDetectionMs legacyMs=$legacyDetectionMs jointMs=$jointMs " +
        "newIds=$newIds legacyIds=$legacyIds usableLegacyIds=$usableLegacyIds anchors=$anchorCount " +
        "newPose=$newPoseValid legacyPose=$legacyPoseValid confirmation=$confirmation " +
        "cornerRejects=$cornerRejects rejectedCandidates=($newRejectedCandidates,$legacyRejectedCandidates) " +
        "pose={$poseDetails} joint={$jointDetails} luma={$lumaDetails}"
}

/** 按会话独立限流，每秒最多一条常规诊断，同一会话的倒序时刻不产生日志。 */
class LandingDiagnosticLogGate(private val intervalMs: Long = 1000L) {
    private var sessionId: Long? = null
    private var lastTime = Long.MIN_VALUE

    fun shouldLog(id: Long, time: Long): Boolean {
        if (sessionId != id) { sessionId = id; lastTime = time; return true }
        if (time < lastTime || time - lastTime < intervalMs) return false
        lastTime = time
        return true
    }
}
