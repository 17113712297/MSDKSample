package com.example.msdksample

/**
 * 按机巢类型区分的下降/交接门限。
 *
 * - 新版机巢（CODE 5x5 双大码）：视觉精度高，沿用最初的严格标准；
 * - 旧版机巢的联合定位、悬停稳定和一次交接由 LegacyHoverLandingPolicy 管理。
 *
 * 只影响门限，不影响几何（交接深度、码布局仍由 LandingDockGeometry 决定）。
 */
data class DescentLimits(
    /** 允许开始下降（初次开门）的径向/航向误差 */
    val enterRadialM: Double,
    val enterYawDeg: Double,
    /** 下降中保持开门的径向/航向误差 */
    val holdRadialM: Double,
    val holdYawDeg: Double,
    /** 正常速度所需的径向/航向精度；超出则切慢速蠕降（creepEnabled 时） */
    val normalRadialM: Double,
    val normalYawDeg: Double,
    val creepEnabled: Boolean,
    /** 交接（调用 DJI 自动降落）的径向/航向误差 */
    val handoffRadialM: Double,
    val handoffYawDeg: Double,
    /** 低空带偏差兜底的径向/航向误差 */
    val fallbackRadialM: Double,
    val fallbackYawDeg: Double,
    /** 航向偏差达到该值退回 ALIGN_YAW 重新对齐 */
    val realignYawDeg: Double
)

object LandingLimits {

    /** 新版双码机巢：恢复改动前的严格标准 */
    val NEW_DUAL = DescentLimits(
        enterRadialM = 0.03,
        enterYawDeg = 2.0,
        holdRadialM = 0.04,
        holdYawDeg = 3.0,
        normalRadialM = 0.03,
        normalYawDeg = 2.0,
        creepEnabled = false,
        handoffRadialM = 0.04,
        handoffYawDeg = 3.0,
        fallbackRadialM = 0.04,
        fallbackYawDeg = 3.0,
        realignYawDeg = 3.0
    )

    /** 旧版精度参数，兼容公共精度检查；悬停交接使用专用稳定窗口。 */
    val LEGACY_MULTI = DescentLimits(
        enterRadialM = LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M,
        enterYawDeg = LegacyHoverLandingPolicy.MAX_YAW_ERROR_DEG,
        holdRadialM = 0.04,
        holdYawDeg = 3.0,
        normalRadialM = LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M,
        normalYawDeg = LegacyHoverLandingPolicy.MAX_YAW_ERROR_DEG,
        creepEnabled = false,
        handoffRadialM = LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M,
        handoffYawDeg = LegacyHoverLandingPolicy.MAX_YAW_ERROR_DEG,
        fallbackRadialM = LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M,
        fallbackYawDeg = LegacyHoverLandingPolicy.MAX_YAW_ERROR_DEG,
        realignYawDeg = 3.0
    )

    fun forDock(type: LandingDockType): DescentLimits = when (type) {
        LandingDockType.NEW_DUAL -> NEW_DUAL
        LandingDockType.LEGACY_MULTI -> LEGACY_MULTI
    }
}
