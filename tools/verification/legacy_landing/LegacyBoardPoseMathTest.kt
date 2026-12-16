package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test
import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import kotlin.math.*
import java.util.Random

/** 执行生产估计器；仅OpenCV调用经桌面数值桥，不复制估计器算法。 */
class LegacyBoardPoseMathTest {
    private var diagnostic = ""
    private val distortion = MatOfDouble(0.0,0.0,0.0,0.0,0.0)
    private fun camera(scale: Double = 1.0) = Mat(3,3,CvType.CV_64F).apply {
        put(0,0,1200.0*scale,0.0,960.0*scale,0.0,1200.0*scale,540.0*scale,0.0,0.0,1.0)
    }
    private fun pose(yaw: Double = 0.0, tilt: Double = 0.0): Mat {
        val a = Math.toRadians(yaw); val b = Math.PI + Math.toRadians(tilt)
        val rotation = Mat(3,3,CvType.CV_64F).apply {
            put(0,0,cos(a),-sin(a)*cos(b),sin(a)*sin(b),
                sin(a),cos(a)*cos(b),-cos(a)*sin(b),0.0,sin(b),cos(b))
        }
        return Mat().also { Calib3d.Rodrigues(rotation,it); rotation.release() }
    }
    private fun observations(ids: List<Int>, x: Double = 0.12, y: Double = 0.11, z: Double = 1.5,
        yaw: Double = 15.0, tilt: Double = 0.0, scale: Double = 1.0): List<LegacyBoardPoseEstimator.Observation> {
        val r = pose(yaw,tilt); val t = Mat(3,1,CvType.CV_64F).apply { put(0,0,x,y,z) }
        val k = camera(scale)
        return ids.map { id ->
            val points = MatOfPoint3f().apply { fromList(LegacyMarkerLandingConfig.jointMarkers.getValue(id).corners().map { Point3(it.x,it.y,it.z) }) }
            val pixels = MatOfPoint2f()
            Calib3d.projectPoints(points,r,t,k,distortion,pixels)
            LegacyBoardPoseEstimator.Observation(id,pixels.toArray().toList()).also { points.release(); pixels.release() }
        }.also { r.release(); t.release(); k.release() }
    }
    private fun estimate(items: List<LegacyBoardPoseEstimator.Observation>, scale: Double = 1.0,
        reference: LegacyBoardPoseEstimator.Reference? = null): LegacyBoardPoseEstimator.Result? {
        val estimator = LegacyBoardPoseEstimator(); val k = camera(scale)
        return estimator.estimate(items,k,distortion,scale,reference).also {
            diagnostic = estimator.rejectionReason + " " + estimator.diagnosticDetails
            k.release()
        }
    }
    private fun checkPose(result: LegacyBoardPoseEstimator.Result?, x: Double = 0.12, y: Double = 0.11,
        depth: Double = 1.5, yaw: Double = 15.0) {
        assertNotNull(diagnostic,result)
        assertEquals(x,result!!.x,1e-4); assertEquals(y,result.y,1e-4)
        assertEquals(depth,result.depth,1e-4); assertEquals(yaw,result.yaw,1e-3)
    }

    @Test fun everyConfiguredMarkerAloneRecoversTheSameBoardCenterAtAllHandoffDepths() {
        for (id in LegacyMarkerLandingConfig.jointMarkers.keys) for (depth in listOf(0.6,1.5,2.5)) {
            val result = estimate(observations(listOf(id),z=depth))
            checkPose(result,depth=depth)
            assertEquals(listOf(id),result!!.markerIds)
        }
    }
    @Test fun twoMediumOrSmallMarkersWorkWithoutAnyCornerAnchor() {
        for (ids in listOf(listOf(5,7),listOf(10,16),listOf(5,10))) {
            val result = estimate(observations(ids))
            checkPose(result); assertEquals(ids.sorted(),result!!.markerIds)
        }
    }
    @Test fun allVisibleConsistentMarkersAreJointlyUsed() {
        val ids = LegacyMarkerLandingConfig.jointMarkers.keys.toList()
        val result = estimate(observations(ids))
        checkPose(result); assertEquals(ids.sorted(),result!!.markerIds)
        assertTrue(result.quality.handoffReady)
    }
    @Test fun corruptedWholeMarkerIsRejectedAndRemainingTwoMarkersCanCorrect() {
        val items = observations(listOf(1,2,5)).map { observation ->
            if (observation.id == 5) observation.copy(corners=observation.corners.map { Point(it.x+100,it.y+60) }) else observation
        }
        val result = estimate(items)
        checkPose(result); assertEquals(listOf(1,2),result!!.markerIds)
    }
    @Test fun oneBadCornerDoesNotDiscardOtherVisibleMarkers() {
        val items = observations(listOf(1,2,3)).map { observation ->
            if (observation.id == 3) observation.copy(corners=observation.corners.mapIndexed { i,p -> if(i==0) Point(p.x+100,p.y) else p }) else observation
        }
        val result = estimate(items)
        checkPose(result); assertEquals(listOf(1,2),result!!.markerIds)
    }
    @Test fun switchingMarkersDoesNotSwitchTheControlledBoardOrigin() {
        val result = estimate(observations(listOf(1)))!!
        val reference = LegacyBoardPoseEstimator.Reference(result.x,result.y,result.depth,result.yaw)
        checkPose(estimate(observations(listOf(5)),reference=reference))
        checkPose(estimate(observations(listOf(10,16)),reference=reference))
    }
    @Test fun downsampledCoordinatesPreservePoseAndOriginalPixelQualityUnits() {
        val full = estimate(observations(listOf(1,5)))!!
        val half = estimate(observations(listOf(1,5),scale=0.5),scale=0.5)!!
        checkPose(half)
        assertEquals(full.quality.totalAreaPx,half.quality.totalAreaPx,1e-5)
    }
    @Test fun tinySingleMarkerCanCorrectButCannotHandoffOnItsSmallResidualAlone() {
        val result = estimate(observations(listOf(10)))!!
        assertTrue(result.quality.correctionReady)
        assertFalse(result.quality.handoffReady)
    }
    @Test fun inconsistentEqualSizeMarkersWithoutHistoryAreNotArbitrarilySelected() {
        val items = observations(listOf(1,2)).map { observation ->
            if(observation.id==2) observation.copy(corners=observation.corners.map { Point(it.x+150,it.y) }) else observation
        }
        assertNull(estimate(items))
        checkPose(estimate(items,reference=LegacyBoardPoseEstimator.Reference(0.12,0.11,1.5,15.0)))
    }
    @Test fun excessiveTiltAndTemporalJumpRemainRejected() {
        assertNull(estimate(observations(listOf(1,2,3),tilt=25.0)))
        assertNull(estimate(observations(listOf(1),x=0.5),reference=LegacyBoardPoseEstimator.Reference(0.12,0.11,1.5,15.0)))
    }
    @Test fun excludedUnknownDuplicateAndIncompleteInputsRemainRejected() {
        val good = observations(listOf(1)).single()
        assertNull(estimate(emptyList()))
        assertNull(estimate(listOf(good,good)))
        assertNull(estimate(listOf(good.copy(id=6))))
        assertNull(estimate(listOf(good.copy(id=12))))
        assertNull(estimate(listOf(good.copy(corners=good.corners.take(3)))))
        assertNull(estimate(listOf(good.copy(corners=listOf(Point(Double.NaN,0.0))+good.corners.drop(1)))))
    }
    @Test fun noisyJointGeometryCanRemainUsableOnlyForLimitedCorrection() {
        val rng = Random(2026)
        val noisy = observations(listOf(1,2,3,4)).map { observation ->
            observation.copy(corners=observation.corners.map { Point(it.x+rng.nextGaussian()*3.0,it.y+rng.nextGaussian()*3.0) })
        }
        val result = estimate(noisy)
        assertNotNull(diagnostic,result)
        assertTrue(result!!.quality.correctionReady)
        assertFalse(result.quality.handoffReady)
    }

    @Test fun aShortMissKeepsAReferenceForRecoveringConflictingMarkersButNeverPastExpiry() {
        val first = estimate(observations(listOf(1)))!!
        val history = LegacyPoseHistory()
        history.record(1,1000,first.x,first.y,first.depth,first.yaw)
        val conflict = observations(listOf(1,2)).map { observation ->
            if(observation.id==2) observation.copy(corners=observation.corners.map { Point(it.x+150,it.y) }) else observation
        }
        // 中间识别失败不更新参考；仍必须求出新的有效位姿，参考本身不交给控制器。
        val hint = history.recent(1,1400)!!
        checkPose(estimate(conflict,reference=LegacyBoardPoseEstimator.Reference(hint.x,hint.y,hint.depth,hint.yaw)))
        assertNull(history.recent(1,2001))
        assertNull(history.recent(2,1400))
        assertNull(estimate(conflict))
    }

    @Test fun duplicateIdsCanBeRemovedWhileAnotherUniqueMarkerStillLocatesTheBoard() {
        val original = observations(listOf(1,5))
        val duplicate = original[0].copy(corners=original[0].corners.map { Point(it.x+150,it.y) })
        val items = listOf(original[0],duplicate,original[1])
        val indices = LegacyMarkerSelection.uniqueIndices(items.map { it.id }.toIntArray())
        assertEquals(listOf(2),indices)
        val result = estimate(indices.map { items[it] })
        checkPose(result)
        assertEquals(listOf(5),result!!.markerIds)
    }
}
