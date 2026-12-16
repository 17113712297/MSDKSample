package com.example.msdksample

import org.opencv.calib3d.Calib3d
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Point
import org.opencv.core.Point3
import kotlin.math.*

/** 仅旧板降落：单个已知码可求板中心，多码联合拟合；异常码按整码剔除。 */
class LegacyBoardPoseEstimator {
    data class Observation(val id: Int, val corners: List<Point>)
    data class Reference(val x: Double, val y: Double, val depth: Double, val yaw: Double)
    data class Result(val x: Double, val y: Double, val depth: Double, val yaw: Double,
        val markerIds: List<Int>, val rmsErrorPx: Double, val quality: LegacyPoseQuality)

    var rejectionReason = ""
        private set
    var diagnosticDetails = "尚未求解"
        private set

    fun estimate(observations: List<Observation>, cameraMatrix: Mat,
        distortion: MatOfDouble, imageScale: Double, reference: Reference? = null): Result? {
        rejectionReason = ""
        diagnosticDetails = "inputIds=${observations.map { it.id }}"
        fun reject(reason: String): Result? {
            rejectionReason = reason; diagnosticDetails += " reject=$reason"; return null
        }
        if (!imageScale.isFinite() || imageScale <= 0.0 || observations.size < LegacyMarkerLandingConfig.MIN_VISIBLE_MARKERS || observations.any {
                it.id !in LegacyMarkerLandingConfig.jointMarkers || it.corners.size != 4 ||
                    it.corners.any { p -> !p.x.isFinite() || !p.y.isFinite() }
            } || observations.map { it.id }.distinct().size != observations.size)
            return reject("旧板无完整已知码，或角点/ID无效及重复")

        val objectPoints = MatOfPoint3f(); val imagePoints = MatOfPoint2f(); val projected = MatOfPoint2f()
        val rvec = Mat(); val tvec = Mat(); val rotation = Mat(); val inliers = Mat()
        var rejectsLogged = 0
        fun fill(items: List<Observation>) {
            objectPoints.fromList(items.flatMap { observation ->
                LegacyMarkerLandingConfig.jointMarkers.getValue(observation.id).corners().map { Point3(it.x, it.y, it.z) }
            })
            imagePoints.fromList(items.flatMap { it.corners })
        }
        fun area(item: Observation): Double = abs(item.corners.indices.sumOf { i ->
            val p = item.corners[i]; val q = item.corners[(i + 1) % 4]; p.x * q.y - q.x * p.y
        }) / (2.0 * imageScale * imageScale)
        fun consistent(items: List<Observation>): List<Observation> {
            fill(items)
            Calib3d.projectPoints(objectPoints, rvec, tvec, cameraMatrix, distortion, projected)
            val predicted = projected.toArray()
            return items.filterIndexed { index, observation ->
                observation.corners.indices.all { corner ->
                    val p = observation.corners[corner]; val q = predicted[index * 4 + corner]
                    val error = hypot(p.x - q.x, p.y - q.y) / imageScale
                    if ((!error.isFinite() || error > LegacyMarkerLandingConfig.COARSE_MAX_CORNER_ERROR_PX) && rejectsLogged++ < 4)
                        diagnosticDetails += " cornerReject(id=${observation.id},px=$error)"
                    error.isFinite() && error <= LegacyMarkerLandingConfig.COARSE_MAX_CORNER_ERROR_PX
                }
            }
        }
        fun refine(items: List<Observation>): Boolean {
            if (items.isEmpty()) return false
            fill(items)
            return Calib3d.solvePnP(objectPoints, imagePoints, cameraMatrix, distortion, rvec, tvec,
                true, Calib3d.SOLVEPNP_ITERATIVE)
        }
        fun distance(a: Result, b: Reference): Double = sqrt((a.x-b.x).pow(2) + (a.y-b.y).pow(2) + (a.depth-b.depth).pow(2))
        fun yawDistance(a: Double, b: Double): Double = abs(((a-b+180.0) % 360.0 + 360.0) % 360.0 - 180.0)

        fun fit(seed: List<Observation>, robust: Boolean): Result? {
            fill(seed)
            val solved = if (robust && seed.size > 1)
                Calib3d.solvePnPRansac(objectPoints, imagePoints, cameraMatrix, distortion, rvec, tvec,
                    false, 100, (LegacyMarkerLandingConfig.RANSAC_ERROR_PX * imageScale).toFloat(),
                    0.99, inliers, Calib3d.SOLVEPNP_ITERATIVE)
            else Calib3d.solvePnP(objectPoints, imagePoints, cameraMatrix, distortion, rvec, tvec,
                false, Calib3d.SOLVEPNP_ITERATIVE)
            if (!solved) return null
            var selected = consistent(observations)
            if (!refine(selected)) return null
            repeat(2) {
                val retained = consistent(selected)
                if (retained.size != selected.size) {
                    if (!refine(retained)) return null
                    selected = retained
                }
            }
            if (consistent(selected).size != selected.size) return null
            val actual = imagePoints.toArray(); val predicted = projected.toArray()
            val errors = actual.indices.map { i -> hypot(actual[i].x-predicted[i].x, actual[i].y-predicted[i].y) / imageScale }
            val rms = sqrt(errors.sumOf { it * it } / errors.size)
            val quality = LegacyPoseQuality(selected.map { it.id }.sorted(), rms, errors.max(), selected.sumOf { area(it) })
            if (!quality.correctionReady) {
                diagnosticDetails += " coarseQualityRejected=$quality"
                return null
            }
            Calib3d.Rodrigues(rvec, rotation)
            val x = tvec.get(0, 0)[0]; val y = tvec.get(1, 0)[0]; val z = tvec.get(2, 0)[0]
            val nx = rotation.get(0, 2)[0]; val ny = rotation.get(1, 2)[0]; val nz = rotation.get(2, 2)[0]
            val depth = abs(nx*x + ny*y + nz*z)
            val yaw = Math.toDegrees(atan2(rotation.get(0, 1)[0], -rotation.get(1, 1)[0]))
            val normalLimit = -cos(Math.toRadians(LegacyMarkerLandingConfig.MAX_BOARD_TILT_DEG))
            if (!listOf(x,y,z,depth,yaw,nz).all { it.isFinite() } || z !in 0.05..30.0 ||
                depth <= 0.05 || hypot(x,y) > 8.0 || nz > normalLimit || objectPoints.toArray().any {
                    rotation.get(2,0)[0]*it.x + rotation.get(2,1)[0]*it.y + z <= 0.05
                }) {
                diagnosticDetails += " poseRejected(x=$x,y=$y,z=$z,depth=$depth,yaw=$yaw,normalZ=$nz)"
                return null
            }
            val result = Result(x,y,depth,yaw,quality.markerIds,rms,quality)
            if (reference != null && (distance(result,reference) > DualMarkerLandingConfig.MAX_POSITION_JUMP_M ||
                    yawDistance(yaw,reference.yaw) > DualMarkerLandingConfig.MAX_YAW_JUMP_DEG)) return null
            return result
        }

        try {
            val candidates = arrayListOf<Result>()
            fun attempt(seed: List<Observation>, robust: Boolean) {
                runCatching { fit(seed, robust) }.onSuccess { if (it != null) candidates.add(it) }
                    .onFailure { diagnosticDetails += " seedException=${it.javaClass.simpleName}" }
            }
            attempt(observations, robust = true)
            // RANSAC 的初始解可能把轻微噪声误分成整码异常；再尝试全体最小二乘，
            // 仍逐码检查残差/朝向，不能绕过质量门。干净画面不额外求解。
            if (observations.size > 1 && (candidates.maxOfOrNull { it.markerIds.size } ?: 0) < observations.size)
                attempt(observations, robust = false)
            // 正常联合解只求一次；联合失败/仅剩单码时，最多尝试两个大像素面积的种子。
            if (observations.size > 1 && (candidates.isEmpty() || candidates.maxOf { it.markerIds.size } == 1)) {
                observations.sortedByDescending { area(it) }.take(2).forEach { seed ->
                    attempt(listOf(seed), robust = false)
                }
            }
            if (candidates.isEmpty()) return reject("旧板单码/多码定位未通过几何、朝向或连续性检查")
            val best = candidates.sortedWith(compareByDescending<Result> { it.markerIds.size }
                .thenBy { if (reference != null) distance(it,reference) else 0.0 }
                .thenByDescending { it.quality.totalAreaPx }.thenBy { it.rmsErrorPx }).first()
            if (reference == null && best.markerIds.size == 1 && candidates.any { other ->
                    other.markerIds != best.markerIds && other.quality.totalAreaPx * 2 >= best.quality.totalAreaPx &&
                        (distance(other, Reference(best.x,best.y,best.depth,best.yaw)) > 0.05 || yawDistance(other.yaw,best.yaw) > 3.0)
                }) return reject("旧板可见码位姿互相矛盾，尚无历史依据选取可靠码")
            diagnosticDetails += " mode=${if (best.markerIds.size == 1) "single" else "joint"} retained=${best.markerIds} " +
                "rmsPx=${best.rmsErrorPx} maxCornerPx=${best.quality.maxCornerErrorPx} areaPx=${best.quality.totalAreaPx} " +
                "handoffQuality=${best.quality.handoffReady} pose=(${best.x},${best.y},${best.depth},${best.yaw})"
            return best
        } catch (error: Exception) {
            return reject("旧板单码/联合定位异常: ${error.message}")
        } finally {
            objectPoints.release(); imagePoints.release(); projected.release()
            rvec.release(); tvec.release(); rotation.release(); inliers.release()
        }
    }
}
