package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.hypot
import kotlin.math.sqrt

class LegacyAdaptiveLandingTest {
    private fun quality(ids: List<Int> = listOf(1), rms: Double = 1.0, worst: Double = 2.0, area: Double = 2000.0) =
        LegacyPoseQuality(ids, rms, worst, area)
    private fun sample(gate: LegacyHoverHandoffGate, time: Long, motion: Boolean = true, pose: Boolean = true) =
        gate.update(time + 10, time, 0.0, 0.0, 0.0, 1.7, motion, pose)

    @Test fun oneKnownSmallOrLargeMarkerCanCorrectWithoutRequiringAnAnchor() {
        for (id in listOf(1, 2, 3, 4, 5, 7, 10, 16)) {
            val q = quality(listOf(id))
            assertTrue(q.correctionReady)
            assertTrue(q.handoffReady)
            assertEquals(0.06, q.horizontalSpeedCap, 0.0)
            assertEquals(10.0, q.yawRateCap, 0.0)
        }
    }

    @Test fun unknownExcludedDuplicateAndNonFiniteQualityCannotDriveCorrection() {
        val bad = listOf(quality(emptyList()), quality(listOf(6)), quality(listOf(12)), quality(listOf(1,1)),
            quality(rms = Double.NaN), quality(worst = Double.POSITIVE_INFINITY), quality(area = Double.NaN),
            quality(rms = -1.0), quality(worst = 8.01), quality(rms = 5.01))
        for (q in bad) {
            assertFalse(q.correctionReady); assertFalse(q.handoffReady)
            assertEquals(0.0, q.horizontalSpeedCap, 0.0)
        }
    }

    @Test fun coarseGeometryCanCorrectButCannotAuthorizeHandoff() {
        val q = quality(listOf(1,5), rms = 4.0, worst = 7.0)
        assertTrue(q.correctionReady); assertFalse(q.handoffReady)
        assertEquals(0.08, q.horizontalSpeedCap, 0.0)
        assertEquals(12.0, q.yawRateCap, 0.0)
    }

    @Test fun preciseMultiMarkerPoseRestoresOriginalControlCaps() {
        val q = quality(listOf(5,7))
        assertTrue(q.handoffReady)
        assertEquals(0.15, q.horizontalSpeedCap, 0.0)
        assertEquals(20.0, q.yawRateCap, 0.0)
    }

    @Test fun smallPixelFootprintCannotUsePerfectSingleMarkerResidualToSkipQualityGate() {
        assertTrue(quality(rms = 0.0, worst = 0.0, area = 500.0).correctionReady)
        assertFalse(quality(rms = 0.0, worst = 0.0, area = 500.0).handoffReady)
        assertTrue(quality(rms = 2.5, worst = 4.0, area = 1600.0).handoffReady)
        assertFalse(quality(rms = 2.5001).handoffReady)
    }

    @Test fun legacyLocksFirstUniqueValidFrameButAmbiguousOrInvalidTimeDoesNotLock() {
        val session = LandingDockSession(); val id = session.begin()
        assertNull(session.observe(id, false, true, 0))
        assertNull(session.observe(id, true, true, 1000))
        assertNull(session.observe(id, false, false, 1100))
        assertEquals(LandingDockType.LEGACY_MULTI, session.observe(id, false, true, 1200))
        assertEquals(1, session.confirmationStatus().frames)
        assertEquals(1, LandingDockSession.requiredFrames(session.lockedType()))
    }

    @Test fun newDockStillRequiresTenFramesAndFiveHundredMilliseconds() {
        val session = LandingDockSession(); val id = session.begin()
        repeat(9) { assertNull(session.observe(id, true, false, 1000L + it * 100)) }
        assertNull(session.lockedType())
        assertEquals(LandingDockType.NEW_DUAL, session.observe(id, true, false, 1900))
        assertEquals(10, LandingDockSession.requiredFrames(session.lockedType()))
        val fast = LandingDockSession(); val fastId = fast.begin()
        repeat(10) { assertNull(fast.observe(fastId, true, false, 1000L + it * 50)) }
        assertEquals(LandingDockType.NEW_DUAL, fast.observe(fastId, true, false, 1500))
    }

    @Test fun legacyImmediateLockStillRejectsExpiredSessionAndDoesNotReplaceLockedNewDock() {
        val session = LandingDockSession(); val id = session.begin()
        repeat(11) { session.observe(id, true, false, 1000L + it * 50) }
        assertEquals(LandingDockType.NEW_DUAL, session.observe(id, false, true, 2000))
        session.freeze(); val next = session.begin()
        assertNull(session.observe(id, false, true, 3000))
        assertNull(session.lockedType())
        assertEquals(LandingDockType.LEGACY_MULTI, session.observe(next, false, true, 3100))
    }

    @Test fun boundedPositionYawAndDepthNoiseCanSettleWithoutRelaxingAbsoluteAlignment() {
        val gate = LegacyHoverHandoffGate()
        repeat(4) { i ->
            val sign = if (i % 2 == 0) 1 else -1
            val time = 1000L + i * 500
            assertEquals(i == 3, gate.update(time+10,time,sign*0.015,0.0,sign*0.8,1.7+sign*0.02,true))
        }
        assertFalse(gate.update(3010,3000,0.031,0.0,0.0,1.7,true))
        assertFalse(gate.update(3510,3500,0.0,0.0,2.0,1.7,true))
    }

    @Test fun lowQualityPoseCannotBorrowStableHistoryToHandoff() {
        val gate = LegacyHoverHandoffGate()
        assertFalse(sample(gate,1000)); assertFalse(sample(gate,1500))
        assertFalse(sample(gate,2000,pose=false))
        assertTrue(gate.status.blocking.contains("定位质量"))
        assertFalse(sample(gate,2500))
        assertTrue(sample(gate,3000))
    }

    @Test fun briefMotionExcursionPreservesHistoryButNeedsTwoPostEventFrames() {
        val gate = LegacyHoverHandoffGate()
        assertFalse(sample(gate,1000)); assertFalse(sample(gate,1500))
        gate.onMotionNotReady(1700); gate.onMotionNotReady(1750)
        assertFalse(gate.update(1800,1700,0.0,0.0,0.0,1.7,true)) // 中断前拍下的延迟帧不能用于恢复。
        assertFalse(sample(gate,2000)); assertTrue(sample(gate,2500))
    }

    @Test fun sustainedMotionCannotReuseEarlierStableEvidence() {
        val gate = LegacyHoverHandoffGate()
        assertFalse(sample(gate,1000)); assertFalse(sample(gate,1500))
        gate.onMotionNotReady(1700); gate.onMotionNotReady(2700)
        for (time in listOf(3000L,3500L,4000L)) assertFalse(sample(gate,time))
        assertTrue(sample(gate,4500))
    }

    @Test fun burstMissCountDoesNotResetEvidenceBeforeTimeGapExpires() {
        val gate = LegacyHoverHandoffGate()
        assertFalse(sample(gate,1000)); assertFalse(sample(gate,1500))
        gate.onVisionGap(1700,50); gate.onVisionGap(1800,25)
        assertFalse(sample(gate,2000)); assertTrue(sample(gate,2500))
    }

    @Test fun longLossStillRequiresAnEntireNewWindow() {
        val gate = LegacyHoverHandoffGate()
        for (time in listOf(1000L,1500L,2000L)) assertFalse(sample(gate,time))
        gate.onVisionGap(3001,100)
        for (time in listOf(3500L,4000L,4500L)) assertFalse(sample(gate,time))
        assertTrue(sample(gate,5000))
    }

    @Test fun movingPoseNeverUsesTheExpandedJitterBoundsAsPermissionToDrift() {
        val gate = LegacyHoverHandoffGate()
        repeat(4) { i ->
            val time = 1000L + i*500
            assertFalse(gate.update(time+10,time,i*0.006,0.0,i*0.3,1.7+i*0.008,true))
        }
        assertTrue(gate.status.blocking.contains("漂移") || gate.status.blocking.contains("变化"))
    }

    @Test fun noProgressTimesOutAtThirtySeconds() {
        val progress = LegacyAlignmentProgress()
        assertFalse(progress.timedOut(1000,0.5,20.0))
        assertFalse(progress.timedOut(30999,0.5,20.0))
        assertTrue(progress.timedOut(31000,0.5,20.0))
    }

    @Test fun genuineProgressCanExtendButNeverBeyondSixtySeconds() {
        val progress = LegacyAlignmentProgress()
        repeat(12) { i -> assertFalse(progress.timedOut(1000L+i*5000,2.0-i*0.05,20.0)) }
        assertTrue(progress.timedOut(61000,1.3,10.0))
    }

    @Test fun oscillationsDoNotResetTheNoProgressClockAndResetStartsNewTask() {
        val progress = LegacyAlignmentProgress()
        assertFalse(progress.timedOut(1000,0.5,0.0))
        for (i in 1..5) assertFalse(progress.timedOut(1000L+i*5000,if(i%2==0)0.5 else 0.6,0.0))
        assertTrue(progress.timedOut(31000,0.5,0.0))
        progress.reset()
        assertFalse(progress.timedOut(32000,0.5,0.0))
    }

    @Test fun duplicateKnownIdsAreAllDiscardedWithoutDiscardingOtherUniqueMarkers() {
        val ids = intArrayOf(1,1,5,6,999,7,7,10)
        assertEquals(setOf(1,7),LegacyMarkerSelection.duplicateIds(ids))
        assertEquals(listOf(2,7),LegacyMarkerSelection.uniqueIndices(ids))
        assertEquals(listOf(5,10),LegacyMarkerSelection.uniqueIndices(ids).map { ids[it] })
        assertTrue(LegacyMarkerSelection.uniqueIndices(intArrayOf(1,1)).isEmpty())
    }

    @Test fun uniqueMarkerSelectionKeepsInputOrderAndUnknownIdsCannotBecomeCandidates() {
        assertEquals(listOf(0,1,2),LegacyMarkerSelection.uniqueIndices(intArrayOf(16,1,5)))
        assertTrue(LegacyMarkerSelection.uniqueIndices(intArrayOf(6,8,999)).isEmpty())
    }

    @Test fun shortDropoutReferenceExpiresAndCannotCrossSessionOrLookIntoTheFuture() {
        val history = LegacyPoseHistory()
        history.record(1,1000,0.1,0.0,1.5,0.0)
        assertNotNull(history.recent(1,1500))
        assertNotNull(history.recent(1,2000))
        assertNull(history.recent(1,2001))
        assertNull(history.recent(1,999))
        assertNull(history.recent(2,1500))
        assertNull(history.recent(null,1500))
        history.reset()
        assertNull(history.recent(1,1500))
    }

    @Test fun invalidRepeatedAndLateHistoryWritesCannotRenewOrReplaceReference() {
        val history = LegacyPoseHistory()
        history.record(2,1000,0.1,0.0,1.5,0.0)
        history.record(2,1000,0.9,0.0,1.5,0.0)
        history.record(2,900,0.9,0.0,1.5,0.0)
        history.record(2,1200,Double.NaN,0.0,1.5,0.0)
        history.record(1,1300,0.9,0.0,1.5,0.0)
        val entry = history.recent(2,1500)!!
        assertEquals(1000L,entry.timestamp)
        assertEquals(0.1,entry.x,0.0)
        assertNull(history.recent(2,2001))
    }

    @Test fun finalVectorLimitCorrectsOvershootCreatedByIndependentAxisSmoothing() {
        for (cap in listOf(0.06,0.15)) {
            val currentX = if(cap==0.06)0.04 else 0.14
            val targetX = if(cap==0.06)0.055 else 0.145
            val currentY = sqrt(cap*cap-currentX*currentX)
            val targetY = sqrt(cap*cap-targetX*targetX)
            val pitch = currentX+(targetX-currentX).coerceIn(-0.0125,0.0125)
            val roll = currentY+(targetY-currentY).coerceIn(-0.0125,0.0125)
            assertTrue("Adversarial transition no longer reproduces overshoot",hypot(pitch,roll)>cap)
            val limited = LegacyControlLimits.horizontal(pitch,roll,cap)
            assertTrue(hypot(limited.first,limited.second)<=cap+1e-12)
            assertTrue(limited.first>0.0 && limited.second>0.0)
        }
    }

    @Test fun vectorLimitDoesNotIncreaseSmallCommandsAndInvalidValuesBecomeZero() {
        assertEquals(0.01 to -0.02,LegacyControlLimits.horizontal(0.01,-0.02,0.06))
        for (bad in listOf(Double.NaN,Double.POSITIVE_INFINITY)) {
            assertEquals(0.0 to 0.0,LegacyControlLimits.horizontal(bad,0.0,0.06))
            assertEquals(0.0 to 0.0,LegacyControlLimits.horizontal(0.0,0.0,bad))
        }
        assertEquals(0.0 to 0.0,LegacyControlLimits.horizontal(0.1,0.1,0.0))
    }

    @Test fun deadlineCanExpireWithoutAnotherVisionUpdateIncludingClockStartingAtZero() {
        val progress = LegacyAlignmentProgress()
        assertFalse(progress.expired(100000))
        progress.start(0)
        assertFalse(progress.expired(29999))
        assertTrue(progress.expired(30000))
        progress.reset()
        progress.start(1000)
        assertFalse(progress.timedOut(2000,1.0,0.0))
        assertFalse(progress.expired(31999))
        assertTrue(progress.expired(32000))
    }

    @Test fun hardDeadlineStillExpiresWithoutNewFramesDespiteEarlierProgress() {
        val progress = LegacyAlignmentProgress()
        progress.start(1000)
        for(i in 0..11) assertFalse(progress.timedOut(1000L+i*5000,2.0-i*0.05,0.0))
        assertFalse(progress.expired(60999))
        assertTrue(progress.expired(61000))
    }

    @Test fun settledControlTicksBreakContinuousMotionFailureEvenBetweenVisionFrames() {
        val gate = LegacyHoverHandoffGate()
        for(time in listOf(1000L,1500L,2000L)) assertFalse(sample(gate,time))
        gate.onMotionState(2100,false)
        gate.onMotionState(2400,true)
        gate.onMotionState(3000,false)
        gate.onMotionState(3100,false)
        assertEquals(3,gate.status.inlierFrames)
        gate.onMotionState(3200,true)
        assertFalse(sample(gate,3300)) // 超过新帧间隔后仍须重新收集，不能凭旧历史降落。
    }
}
