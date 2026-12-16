package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LandingSafetyPolicyTest {
    @Test fun closedDescentGateRecoversOnceYawConvergesInsideEnterThreshold() {
        val gate = LandingAlignmentGate()
        var yaw = 4.0
        // 进门槛是 3°，4° 时门必须保持关闭
        assertFalse(gate.update(0.02, yaw, true, LandingLimits.NEW_DUAL))
        repeat(20) {
            yaw -= LandingSafetyPolicy.alignmentYawRate(yaw) * 0.1
            gate.update(0.02, yaw, true, LandingLimits.NEW_DUAL)
        }
        assertTrue(gate.open)
        assertTrue(kotlin.math.abs(yaw) < LandingLimits.NEW_DUAL.enterYawDeg)
    }

    @Test fun lowAltitudeFallbackRequiresEnvelopeAndStability() {
        val handoff = 0.60
        assertTrue(LandingSafetyPolicy.lowAltitudeFallbackAllowed(0.70, handoff, 0.08, 6.0, true, true, true, 0.10, 8.0))
        assertTrue(LandingSafetyPolicy.lowAltitudeFallbackAllowed(0.60, handoff, 0.10, 7.9, true, true, true, 0.10, 8.0))
        // 太高 / 偏太多 / 航向太大 / 门关 / 稳定帧不足 / 非法值 都不允许兜底
        assertFalse(LandingSafetyPolicy.lowAltitudeFallbackAllowed(0.90, handoff, 0.08, 6.0, true, true, true, 0.10, 8.0))
        assertFalse(LandingSafetyPolicy.lowAltitudeFallbackAllowed(0.70, handoff, 0.12, 6.0, true, true, true, 0.10, 8.0))
        assertFalse(LandingSafetyPolicy.lowAltitudeFallbackAllowed(0.70, handoff, 0.08, 9.0, true, true, true, 0.10, 8.0))
        assertFalse(LandingSafetyPolicy.lowAltitudeFallbackAllowed(0.70, handoff, 0.08, 6.0, false, true, true, 0.10, 8.0))
        assertFalse(LandingSafetyPolicy.lowAltitudeFallbackAllowed(0.70, handoff, 0.08, 6.0, true, false, true, 0.10, 8.0))
        assertFalse(LandingSafetyPolicy.lowAltitudeFallbackAllowed(0.70, handoff, 0.08, 6.0, true, true, false, 0.10, 8.0))
        assertFalse(LandingSafetyPolicy.lowAltitudeFallbackAllowed(Double.NaN, handoff, 0.08, 6.0, true, true, true, 0.10, 8.0))
    }
    @Test fun missingCommandCallbackExpiresAndLateCallbackCannotCompleteRetry() {
        val request = LandingCommandRequest()
        val first = request.begin(1000)
        assertFalse(request.expire(8999))
        assertTrue(request.pending)
        assertTrue(request.expire(9000))
        assertFalse(request.pending)
        val retry = request.begin(9000)
        assertFalse(request.complete(first))
        assertTrue(request.pending)
        assertTrue(request.complete(retry))
        assertFalse(request.pending)
        assertFalse(request.expire(20000))
    }

    @Test fun stoppingTaskInvalidatesOutstandingCallback() {
        val request = LandingCommandRequest()
        val old = request.begin(1000)
        request.invalidate()
        assertFalse(request.complete(old))
        val current = request.begin(2000)
        assertFalse(request.complete(old))
        assertTrue(request.complete(current))
    }

    @Test fun descentStallRetriesAtTenSecondsAndStopsAtTwentySeconds() {
        val watchdog = LandingDescentWatchdog()
        assertEquals(LandingDescentWatchdog.Action.CONTINUE, watchdog.update(1000, 1.2))
        assertEquals(LandingDescentWatchdog.Action.CONTINUE, watchdog.update(10999, 1.2))
        assertEquals(LandingDescentWatchdog.Action.RETRY, watchdog.update(11000, 1.2))
        assertEquals(LandingDescentWatchdog.Action.CONTINUE, watchdog.update(20999, 1.2))
        assertEquals(LandingDescentWatchdog.Action.STOP, watchdog.update(21000, 1.2))
    }

    @Test fun genuineDescentAfterRecoveryRestartsProgressWindow() {
        val watchdog = LandingDescentWatchdog()
        watchdog.update(1000, 1.2)
        assertEquals(LandingDescentWatchdog.Action.RETRY, watchdog.update(11000, 1.2))
        assertEquals(LandingDescentWatchdog.Action.CONTINUE, watchdog.update(12000, 1.17))
        assertEquals(LandingDescentWatchdog.Action.CONTINUE, watchdog.update(21000, 1.17))
        assertEquals(LandingDescentWatchdog.Action.RETRY, watchdog.update(22000, 1.17))
        watchdog.reset()
        assertEquals(LandingDescentWatchdog.Action.CONTINUE, watchdog.update(50000, 1.17))
    }

    @Test fun smallDepthNoiseAndInvalidMeasurementsCannotResetProgressWindow() {
        val watchdog = LandingDescentWatchdog()
        watchdog.update(1000, 0.60)
        watchdog.update(4000, 0.595)
        watchdog.update(6000, 0.605)
        watchdog.update(9000, Double.NaN)
        assertEquals(LandingDescentWatchdog.Action.RETRY, watchdog.update(11000, 0.60))
        assertEquals(LandingDescentWatchdog.Action.STOP, watchdog.update(21000, 0.60))
    }

    @Test fun preflightAndLandingCannotOwnCameraAtSameTime() {
        val gate = VisionOperationGate()
        val preflight = gate.acquire(VisionOperationGate.Owner.PREFLIGHT)!!
        assertNull(gate.acquire(VisionOperationGate.Owner.LANDING))
        assertNull(gate.acquire(VisionOperationGate.Owner.PREFLIGHT))
        gate.release(preflight)
        val landing = gate.acquire(VisionOperationGate.Owner.LANDING)!!
        gate.release(preflight) // 迟到的预检结束回调不能解锁新的降落。
        assertTrue(gate.owns(landing))
        assertNull(gate.acquire(VisionOperationGate.Owner.PREFLIGHT))
        gate.release(landing)
        assertNotNull(gate.acquire(VisionOperationGate.Owner.PREFLIGHT))
    }

    @Test fun simultaneousRequestsHaveOnlyOneWinner() {
        val gate = VisionOperationGate()
        val ready = CountDownLatch(8)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val winners = Collections.synchronizedList(mutableListOf<VisionOperationGate.Lease>())
        repeat(8) { index -> Thread {
            ready.countDown()
            start.await()
            gate.acquire(VisionOperationGate.Owner.entries[index % 2])?.let { winners.add(it) }
            done.countDown()
        }.start() }
        assertTrue(ready.await(3, TimeUnit.SECONDS))
        start.countDown()
        assertTrue(done.await(3, TimeUnit.SECONDS))
        assertEquals(1, winners.size)
    }

    @Test fun downwardViewRequiresActualFiniteAttitudeAndBodyHeadingAlignment() {
        assertTrue(LandingSafetyPolicy.gimbalReady(-90.0, 0.0, 0.0))
        assertFalse(LandingSafetyPolicy.gimbalReady(-87.0, 0.0, 0.0))
        assertFalse(LandingSafetyPolicy.gimbalReady(-90.0, 4.0, 0.0))
        assertFalse(LandingSafetyPolicy.gimbalReady(-90.0, 0.0, 5.0))
        assertFalse(LandingSafetyPolicy.gimbalReady(Double.NaN, 0.0, 0.0))
    }

    @Test fun handoffRejectsDriftDescentTiltAndUnknownTelemetry() {
        assertTrue(LandingSafetyPolicy.motionSettled(0.03, 0.03, 0.05, 2.0, 2.0))
        assertFalse(LandingSafetyPolicy.motionSettled(0.04, 0.04, 0.0, 0.0, 0.0))
        assertFalse(LandingSafetyPolicy.motionSettled(0.0, 0.0, -0.11, 0.0, 0.0))
        assertFalse(LandingSafetyPolicy.motionSettled(0.0, 0.0, 0.0, 3.1, 0.0))
        assertFalse(LandingSafetyPolicy.motionSettled(Double.NaN, 0.0, 0.0, 0.0, 0.0))
    }

    @Test fun reportedAuthorityRequiresEnabledAdvancedAndMsdkOwnerTogether() {
        assertTrue(LandingSafetyPolicy.authorityValid(true, true, true))
        assertFalse(LandingSafetyPolicy.authorityValid(false, true, true))
        assertFalse(LandingSafetyPolicy.authorityValid(true, false, true))
        assertFalse(LandingSafetyPolicy.authorityValid(true, true, false))
    }

    @Test fun newDualKeepsOriginalStrictGate() {
        val gate = LandingAlignmentGate()
        val limits = LandingLimits.NEW_DUAL
        assertFalse(gate.update(0.035, 1.0, true, limits))  // 进门槛 3 cm
        assertTrue(gate.update(0.029, 1.0, true, limits))
        assertTrue(gate.update(0.039, 2.5, true, limits))   // 保持上限 4 cm / 3°
        assertFalse(gate.update(0.041, 1.0, true, limits))  // 超过 4 cm 关闭
        assertFalse(gate.update(0.029, 2.5, true, limits))  // 进门槛 2°，2.5° 不开
        assertTrue(gate.update(0.029, 1.5, true, limits))
    }
    @Test fun legacyLimitsFollowHoverHandoffPolicy() {
        // 旧机巢改为“当前高度对中后一次交接”，门限回到严格值（由 LegacyHoverLandingPolicy 给出）。
        val limits = LandingLimits.LEGACY_MULTI
        assertEquals(LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M, limits.enterRadialM, 1e-9)
        assertEquals(LegacyHoverLandingPolicy.MAX_YAW_ERROR_DEG, limits.enterYawDeg, 1e-9)
        assertEquals(LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M, limits.handoffRadialM, 1e-9)
        assertFalse(limits.creepEnabled)

        val gate = LandingAlignmentGate()
        assertFalse(gate.update(0.035, 1.0, true, limits))   // 进门槛 3 cm
        assertTrue(gate.update(0.029, 1.0, true, limits))
        assertTrue(gate.update(0.039, 2.5, true, limits))    // 保持 4 cm / 3°
        assertFalse(gate.update(0.041, 1.0, true, limits))   // 超过 4 cm 关闭
        assertFalse(gate.update(0.029, 2.5, true, limits))   // 进门槛 2°，2.5° 不开
        assertTrue(gate.update(0.029, 1.5, true, limits))
        assertFalse(gate.update(0.029, 1.5, false, limits))  // 失帧立即关
    }

    @Test fun yawControlSlowsNearAlignmentThreshold() {
        assertEquals(1.68, LandingSafetyPolicy.alignmentYawRate(2.1), 1e-9)
        assertEquals(-1.68, LandingSafetyPolicy.alignmentYawRate(-2.1), 1e-9)
        assertEquals(20.0, LandingSafetyPolicy.alignmentYawRate(100.0), 1e-9)
        assertEquals(0.0, LandingSafetyPolicy.alignmentYawRate(Double.NaN), 1e-9)
    }

    /** C：大角度 + 帧率健康时才把上限从 20 提到 35 °/s */
    @Test fun largeYawErrorUsesFastCapOnlyAtHealthyFrameRate() {
        assertEquals(35.0, LandingSafetyPolicy.alignmentYawRate(100.0, 5.0), 1e-9)
        assertEquals(-35.0, LandingSafetyPolicy.alignmentYawRate(-100.0, 5.0), 1e-9)
        assertEquals(20.0, LandingSafetyPolicy.alignmentYawRate(100.0, 2.9), 1e-9)  // 帧率不足，不放大
        assertEquals(20.0, LandingSafetyPolicy.alignmentYawRate(25.0, 5.0), 1e-9)   // 误差不足，不放大
        assertEquals(20.0, LandingSafetyPolicy.alignmentYawRate(30.0, 5.0), 1e-9)   // 恰好 30° 仍走常规上限
        assertEquals(12.0, LandingSafetyPolicy.alignmentYawRate(15.0, 5.0), 1e-9)   // 比例段不受上限影响
    }

    /** A：丢帧时只允许在 300 ms 窗口内保持 yaw 角速度 */
    @Test fun yawHoldWindowIsBounded() {
        assertEquals(300L, LandingSafetyPolicy.YAW_HOLD_MS)
        assertFalse(LandingSafetyPolicy.shouldHoldYaw(1000, 0))        // 还没看到过目标
        assertTrue(LandingSafetyPolicy.shouldHoldYaw(1000, 1000))
        assertTrue(LandingSafetyPolicy.shouldHoldYaw(1300, 1000))      // 刚好 300 ms
        assertFalse(LandingSafetyPolicy.shouldHoldYaw(1301, 1000))     // 超窗口不再保持
        assertFalse(LandingSafetyPolicy.shouldHoldYaw(1000, 1200))     // 时间倒退不保持
    }

    @Test fun frameRateEstimatorIgnoresDuplicatesAndStaleFrames() {
        val est = FrameRateEstimator(window = 4)
        assertEquals(0.0, est.hz(), 1e-9)
        est.record(1000)
        assertEquals(0.0, est.hz(), 1e-9)          // 单帧无法估计
        est.record(1100)
        assertEquals(10.0, est.hz(), 1e-9)
        est.record(1200); est.record(1300); est.record(1400)
        assertEquals(10.0, est.hz(), 1e-9)
        est.record(1400)                            // 重复时间戳不计
        assertEquals(10.0, est.hz(), 1e-9)
        est.record(2000)                            // 窗口滑到 1200..2000 → 3 段 / 0.8 s
        assertEquals(3.75, est.hz(), 1e-9)
        est.reset()
        assertEquals(0.0, est.hz(), 1e-9)
    }

    @Test fun calibratedIntrinsicsScaleButDoNotSilentlyAcceptDifferentCrop() {
        val source = LandingCameraCalibration(1920, 1080, 1400.0, 1390.0, 960.0, 530.0,
            listOf(-0.1, 0.02, 0.001, 0.0, 0.0))
        val scaled = LandingCameraModel.intrinsics(1280, 720, source)!!
        assertTrue(scaled.calibrated)
        assertEquals(1400.0 * 2 / 3, scaled.fx, 1e-9)
        assertEquals(530.0 * 2 / 3, scaled.cy, 1e-9)
        assertEquals(source.distortion, scaled.distortion)
        assertNull(LandingCameraModel.intrinsics(1280, 960, source))
        assertNull(LandingCameraModel.intrinsics(1280, 720, source.copy(fx = Double.NaN)))
        assertNull(LandingCameraModel.intrinsics(1280, 720, source.copy(distortion = listOf(0.0))))
        assertFalse(LandingCameraModel.intrinsics(1280, 720, null)!!.calibrated)
    }

    @Test fun slowProcessorKeepsLatestPendingFrameInsteadOfBuildingBacklog() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val results = Collections.synchronizedList(mutableListOf<Int>())
        val processor = LatestFrameProcessor<Int>({ frame ->
            if (frame == 1) { entered.countDown(); proceed.await() }
            results.add(frame)
            if (frame == 3) finished.countDown()
        }, { throw AssertionError(it) })
        try {
            processor.submit(1)
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            processor.submit(2)
            processor.submit(3)
            proceed.countDown()
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(1, 3), results.toList())
            assertEquals(1L, processor.droppedFrames)
        } finally { proceed.countDown(); processor.close() }
    }

    @Test fun closingProcessorDiscardsPendingFramesAndRejectsNewSubmissions() {
        val entered = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val results = Collections.synchronizedList(mutableListOf<Int>())
        val processor = LatestFrameProcessor<Int>({ frame ->
            results.add(frame)
            entered.countDown()
            try { CountDownLatch(1).await() } catch (_: InterruptedException) { exited.countDown() }
        }, { throw AssertionError(it) })
        processor.submit(1)
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        processor.submit(2)
        processor.close()
        processor.submit(3)
        assertTrue(exited.await(3, TimeUnit.SECONDS))
        assertEquals(listOf(1), results.toList())
    }
}
