package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

class LegacyHoverLandingTest {
    @Test fun anchorModelMatchesRecordedFourCornerLayout() {
        val anchors = LegacyMarkerLandingConfig.anchorIds.map { LegacyMarkerLandingConfig.markers.getValue(it) }
        assertEquals(4, anchors.size)
        assertEquals(setOf(-0.15, 0.15), anchors.map { it.x }.toSet())
        assertEquals(setOf(-0.15, 0.15), anchors.map { it.y }.toSet())
        assertTrue(anchors.all { it.sizeM == 0.18 })
        assertEquals(1, LegacyMarkerLandingConfig.MIN_VISIBLE_MARKERS)
        assertFalse(LegacyMarkerLandingConfig.markers.containsKey(6))
        assertFalse(LegacyMarkerLandingConfig.markers.containsKey(8))
    }

    @Test fun installationRotationKeepsMarkerCenterAndSize() {
        val marker = LegacyMarkerLandingConfig.Marker(1, 0.18, -0.15, 0.15, 90.0)
        val corners = marker.corners()
        assertEquals(marker.x, corners.map { it.x }.average(), 1e-9)
        assertEquals(marker.y, corners.map { it.y }.average(), 1e-9)
        assertEquals(-0.24, corners[0].x, 1e-9)
        assertEquals(0.06, corners[0].y, 1e-9)
    }

    @Test fun jointModelExcludesOverlappingHistoricalSmallMarkerCoordinates() {
        assertEquals(setOf(12, 13, 14, 15), LegacyMarkerLandingConfig.jointExcludedIds)
        assertEquals(setOf(1, 2, 3, 4, 5, 7, 10, 16), LegacyMarkerLandingConfig.jointMarkers.keys)
        val markers = LegacyMarkerLandingConfig.jointMarkers.values.toList()
        for (i in markers.indices) {
            for (j in i + 1 until markers.size) {
                val a = markers[i]
                val b = markers[j]
                val halfSum = (a.sizeM + b.sizeM) / 2
                val overlaps = kotlin.math.abs(a.x - b.x) < halfSum && kotlin.math.abs(a.y - b.y) < halfSum
                assertFalse("Overlapping marker models ${a.id}/${b.id}", overlaps)
            }
        }
    }

    @Test fun jointObservationsMustStayStableForDurationAndDistinctFrames() {
        val gate = LegacyHoverHandoffGate()
        for (time in listOf(1000L, 1500L, 2000L)) {
            assertFalse(sample(gate, time))
            assertFalse(sample(gate, time))
        }
        assertFalse(sample(gate, 1900)) // 乱序帧也不累计、不清空已有证据。
        assertTrue(sample(gate, 2500))
        assertEquals(4, gate.status.inlierFrames)
        assertEquals(1500L, gate.status.spanMs)
        assertFalse(sample(gate, 2500)) // 已经稳定也只能由新帧授权。
    }

    @Test fun highFrameRateCannotSkipStableDuration() {
        val gate = LegacyHoverHandoffGate()
        repeat(30) { i ->
            val time = 1000L + i * 50L
            assertFalse(sample(gate, time))
        }
        assertTrue(sample(gate, 2500))
    }

    @Test fun motionLossAndExplicitResetRequireNewEvidence() {
        val gate = LegacyHoverHandoffGate()
        for (time in listOf(1000L, 1500L, 2000L)) assertFalse(sample(gate, time))
        assertFalse(sample(gate, 2000, motionReady = false))
        assertFalse(sample(gate, 2500))
        gate.reset()
        for (time in listOf(3000L, 3500L, 4000L)) assertFalse(sample(gate, time))
        assertTrue(sample(gate, 4500))
        assertFalse(LegacyHoverLandingPolicy.motionReady(0.04, 0.0, 0.0, 0.0, 0.0))
        assertFalse(LegacyHoverLandingPolicy.motionReady(0.0, 0.0, 0.06, 0.0, 0.0))
    }

    @Test fun staleSamplesCannotAuthorizeHandoff() {
        val gate = LegacyHoverHandoffGate()
        repeat(20) { i ->
            val time = 1000L + i * 200L
            assertFalse(gate.update(time + 201, time, 0.0, 0.0, 0.0, 1.7, true))
            assertFalse(sample(gate, time, depth = 0.59))
            assertFalse(sample(gate, time, depth = 2.51))
        }
    }

    @Test fun expandedDepthWindowIncludingBothBoundariesAllowsStableHandoff() {
        for (depth in listOf(0.6, 0.8, 1.1, 1.7, 2.1, 2.5)) {
            val gate = LegacyHoverHandoffGate()
            for (time in listOf(1000L, 1500L, 2000L)) {
                assertFalse("Premature handoff at depth $depth", sample(gate, time, depth = depth))
            }
            assertTrue("Stable handoff rejected at depth $depth", sample(gate, 2500, depth = depth))
        }
    }

    @Test fun anyDepthAllowsHandoffOnceAligned() {
        // 不再限制码距窗口：只要对中稳定，任何深度都应允许交接
        for (depth in listOf(0.6, 1.2, 2.7, 3.5, 5.0)) {
            val gate = LegacyHoverHandoffGate()
            for (time in listOf(1000L, 1500L, 2000L)) {
                assertFalse("Premature handoff at depth $depth", sample(gate, time, depth = depth))
            }
            assertTrue("Stable handoff rejected at depth $depth", sample(gate, 2500, depth = depth))
        }
    }

    @Test fun sustainedJitterWithinLimitsAuthorizesOnlyAfterHoldWindow() {
        val gate = LegacyHoverHandoffGate()
        // 交替 ±2.5 cm 仍在 3 cm 对中范围内：前 4 秒不授权
        repeat(20) { i ->
            val time = 1000L + i * 200L
            val forward = if (i % 2 == 0) -0.025 else 0.025
            assertFalse(sample(gate, time, forward = forward))
        }
        // 连续对中达到 RELAXED_ALIGN_HOLD_MS 后允许带波动交接（新策略）
        assertTrue(sample(gate, 1000L + 20 * 200L, forward = 0.0))
    }

    @Test fun fourSparseFramesMustStillFitInsideTheTimeWindow() {
        val gate = LegacyHoverHandoffGate()
        repeat(15) { i -> assertFalse(sample(gate, 1000L + i * 900)) }
        assertTrue(gate.status.inlierFrames < 4)
    }

    @Test fun sustainedAlignmentForcesHandoffEvenWhenPoseQualityIsLow() {
        val gate = LegacyHoverHandoffGate()
        // 前 6 秒内质量一直不达标：不允许交接
        repeat(30) { i ->
            val time = 1000L + i * 200L
            assertFalse(sample(gate, time, poseReady = false))
        }
        // 连续对中满 ALIGNED_FORCE_HANDOFF_MS 后，即使质量不达标也强制交接
        assertTrue(sample(gate, 1000L + 30 * 200L, poseReady = false))
    }
    @Test fun frameGapBeyondOneSecondRestartsEvidence() {
        val gate = LegacyHoverHandoffGate()
        for (time in listOf(1000L, 1500L, 2000L)) assertFalse(sample(gate, time))
        for (time in listOf(3101L, 3601L, 4101L)) assertFalse(sample(gate, time))
        assertTrue(sample(gate, 4601))
    }

    @Test fun isolatedPositionSpikeDoesNotEraseOtherStableFrames() {
        val gate = LegacyHoverHandoffGate()
        assertFalse(sample(gate, 1000))
        assertFalse(sample(gate, 1500))
        assertFalse(sample(gate, 2000, forward = 0.025))
        assertFalse(sample(gate, 2500))
        assertEquals(3, gate.status.inlierFrames)
        assertTrue(sample(gate, 3000))
        assertEquals(0.8, gate.status.inlierRatio, 1e-9)
    }

    @Test fun latestTwoFramesMustBothAgreeWithStableCluster() {
        val gate = LegacyHoverHandoffGate()
        for (time in listOf(1000L, 1250L, 1500L, 1750L, 2000L, 2250L)) assertFalse(sample(gate, time))
        assertFalse(sample(gate, 2500, forward = 0.025))
        assertFalse(sample(gate, 2750))
        assertTrue(gate.status.blocking.contains("最近两个"))
        assertTrue(sample(gate, 3000))
    }

    @Test fun isolatedYawAndDepthSpikesAreFilteredIndependently() {
        for (axis in listOf("yaw", "depth")) {
            val gate = LegacyHoverHandoffGate()
            assertFalse(sample(gate, 1000))
            assertFalse(sample(gate, 1500))
            assertFalse(sample(gate, 2000, yaw = if (axis == "yaw") 1.5 else 0.0,
                depth = if (axis == "depth") 1.78 else 1.7))
            assertFalse(sample(gate, 2500))
            assertTrue(sample(gate, 3000))
        }
    }

    @Test fun mildAlignmentExcursionNeedsTwoNewAlignedFramesToRecover() {
        for (axis in listOf("position", "yaw")) {
            val gate = LegacyHoverHandoffGate()
            assertFalse(sample(gate, 1000))
            assertFalse(sample(gate, 1500))
            assertFalse(sample(gate, 2000, forward = if (axis == "position") 0.04 else 0.0,
                yaw = if (axis == "yaw") 2.5 else 0.0))
            assertFalse(sample(gate, 2500))
            assertTrue(sample(gate, 3000))
        }
    }

    @Test fun persistentMisalignmentAndLargeExcursionsRequireFreshEvidence() {
        for (large in listOf(false, true)) {
            val gate = LegacyHoverHandoffGate()
            for (time in listOf(1000L, 1500L, 2000L)) assertFalse(sample(gate, time))
            assertFalse(sample(gate, 2250, forward = if (large) 0.06 else 0.04))
            if (!large) assertFalse(sample(gate, 2500, forward = 0.04))
            for (time in listOf(3000L, 3500L, 4000L)) assertFalse(sample(gate, time))
            if (large) assertTrue(sample(gate, 4500)) else {
                assertFalse(sample(gate, 4500))
                assertTrue(sample(gate, 5000))
            }
        }
    }

    @Test fun moreThanTwentyPercentOutliersCannotAuthorizeHandoff() {
        val gate = LegacyHoverHandoffGate()
        // 越界观测（3.5 cm > 3 cm 对中范围）会打断连续对中，不能靠 4 秒放宽通道绕过
        repeat(30) { i ->
            assertFalse(sample(gate, 1000L + i * 400, forward = if (i % 3 == 0) 0.035 else 0.0))
        }
    }

    @Test fun isolatedMissPreservesHistoryButCannotAuthorizeBeforeTwoNewFrames() {
        val gate = LegacyHoverHandoffGate()
        assertFalse(sample(gate, 1000))
        assertFalse(sample(gate, 1500))
        gate.onVisionLost(1800)
        assertFalse(sample(gate, 2000))
        assertTrue(sample(gate, 2500))
    }

    @Test fun shortConsecutiveMissesPreserveEvidenceAndNeedTwoFreshRecoveryFrames() {
        val gate = LegacyHoverHandoffGate()
        assertFalse(sample(gate, 1000))
        assertFalse(sample(gate, 1500))
        gate.onVisionLost(1700)
        gate.onVisionLost(1800)
        assertFalse(sample(gate, 2000))
        assertTrue(sample(gate, 2500))
    }

    @Test fun repeatedControlTicksBetweenFramesDoNotEraseSingleMissHistory() {
        val gate = LegacyHoverHandoffGate()
        assertFalse(sample(gate, 1000))
        assertFalse(sample(gate, 1500))
        gate.onVisionGap(1800, 1)
        gate.onVisionGap(1850, 0)
        gate.onVisionGap(1900, 0)
        assertFalse(sample(gate, 2000))
        assertTrue(sample(gate, 2500))
    }

    @Test fun batchedMissEventsAndLongControlGapsDiscardHistory() {
        for (batched in listOf(true, false)) {
            val gate = LegacyHoverHandoffGate()
            for (time in listOf(1000L, 1500L, 2000L)) assertFalse(sample(gate, time))
            gate.onVisionGap(if (batched) 2250 else 3001, if (batched) 2 else 0)
            for (time in listOf(3500L, 4000L, 4500L)) assertFalse(sample(gate, time))
            assertTrue(sample(gate, 5000))
        }
    }

    @Test fun aLongMissAndStaleMeasurementDiscardOldEvidence() {
        val gate = LegacyHoverHandoffGate()
        for (time in listOf(1000L, 1500L, 2000L)) assertFalse(sample(gate, time))
        gate.onVisionLost(3001)
        for (time in listOf(3500L, 4000L, 4500L)) assertFalse(sample(gate, time))
        assertFalse(gate.update(5201, 5000, 0.0, 0.0, 0.0, 1.7, true))
        assertFalse(sample(gate, 5500))
    }

    @Test fun slowRealDriftCannotHideBehindOutlierRejection() {
        for (axis in listOf("position", "yaw", "depth")) {
            val gate = LegacyHoverHandoffGate()
            repeat(4) { i ->
                assertFalse(sample(gate, 1000L + i * 500,
                    forward = if (axis == "position") i * 0.006 else 0.0,
                    yaw = if (axis == "yaw") i * 0.3 else 0.0,
                    depth = if (axis == "depth") 1.7 + i * 0.008 else 1.7))
            }
            assertTrue(gate.status.blocking.contains(if (axis == "position") "漂移" else "变化"))
        }
    }

    @Test fun boundedNoiseAroundFixedCenterCanAuthorizeHandoff() {
        val gate = LegacyHoverHandoffGate()
        repeat(3) { i ->
            assertFalse(sample(gate, 1000L + i * 500, forward = if (i % 2 == 0) 0.002 else -0.002,
                yaw = if (i % 2 == 0) 0.1 else -0.1, depth = if (i % 2 == 0) 1.702 else 1.698))
        }
        assertTrue(sample(gate, 2500, forward = -0.002, yaw = -0.1, depth = 1.698))
    }

    @Test fun earlyNoiseAgesOutInsteadOfResettingTheWholeHistory() {
        val gate = LegacyHoverHandoffGate()
        repeat(5) { i -> assertFalse(sample(gate, 1000L + i * 500, forward = if (i % 2 == 0) -0.025 else 0.025)) }
        for (time in listOf(3500L, 4000L, 4500L)) assertFalse(sample(gate, time))
        assertTrue(sample(gate, 5000))
    }

    @Test fun absolutePositionAndYawLimitsStillApplyToTheHandoffFrame() {
        for (axis in listOf("position", "yaw")) {
            val gate = LegacyHoverHandoffGate()
            for (time in listOf(1000L, 1500L, 2000L)) assertFalse(sample(gate, time))
            assertFalse(sample(gate, 2500, forward = if (axis == "position") 0.0301 else 0.0,
                yaw = if (axis == "yaw") 2.0 else 0.0))
        }
    }

    @Test fun invalidNumbersAndFutureFramesCannotAuthorizeHandoff() {
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val gate = LegacyHoverHandoffGate()
            for (time in listOf(1000L, 1500L, 2000L)) assertFalse(sample(gate, time))
            assertFalse(sample(gate, 2500, forward = value))
            assertFalse(sample(gate, 3000))
        }
        val gate = LegacyHoverHandoffGate()
        assertFalse(gate.update(1000, 1001, 0.0, 0.0, 0.0, 1.7, true))
    }

    @Test fun lockedLegacyDockCanAlignWithoutAnotherTenFrameWarmup() {
        assertTrue(LandingVisionPolicy.canStartAlignment(LandingDockType.LEGACY_MULTI, 1, 10))
        assertFalse(LandingVisionPolicy.canStartAlignment(LandingDockType.LEGACY_MULTI, 0, 10))
        assertFalse(LandingVisionPolicy.canStartAlignment(null, 10, 10))
        assertFalse(LandingVisionPolicy.canStartAlignment(LandingDockType.NEW_DUAL, 9, 10))
        assertTrue(LandingVisionPolicy.canStartAlignment(LandingDockType.NEW_DUAL, 10, 10))
    }

    private fun sample(gate: LegacyHoverHandoffGate, time: Long, forward: Double = 0.0,
                       right: Double = 0.0, yaw: Double = 0.0, depth: Double = 1.7,
                       motionReady: Boolean = true, poseReady: Boolean = true): Boolean =
        gate.update(time + 10, time, forward, right, yaw, depth, motionReady, poseReady)
}
