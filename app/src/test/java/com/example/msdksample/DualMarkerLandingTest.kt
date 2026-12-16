package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

class DualMarkerLandingTest {
    @Test fun configuredDockConvertsCameraDistanceToFootClearance() {
        assertNull(DualMarkerLandingConfig.landingError())
        assertEquals(0.09, DualMarkerLandingConfig.cameraToBoardAtTouchdownM!!, 1e-9)
        assertEquals(0.59, DualMarkerLandingConfig.handoffDepthM!!, 1e-9)
        assertEquals(0.50, DualMarkerLandingConfig.nestClearanceM(0.59)!!, 1e-9)
        assertEquals(0.0, DualMarkerLandingConfig.nestClearanceM(0.09)!!, 1e-9)
    }

    @Test fun bothMarkersShareTheMidpointOrigin() {
        val front = DualMarkerLandingConfig.corners(0.12, 0.15, 0.0)
        val rear = DualMarkerLandingConfig.corners(0.08, -0.15, 0.0)
        assertEquals(0.0, (front + rear).map { it.x }.average(), 1e-9)
        assertEquals(0.0, (front + rear).map { it.y }.average(), 1e-9)
        assertEquals(0.15, front.map { it.y }.average(), 1e-9)
        assertEquals(-0.15, rear.map { it.y }.average(), 1e-9)
        assertEquals(-0.06, front[0].x, 1e-9)
        assertEquals(0.21, front[0].y, 1e-9)
    }

    @Test fun rotationPreservesCornerCorrespondenceAndCenter() {
        val corners = DualMarkerLandingConfig.corners(0.2, 0.3, 90.0)
        assertEquals(-0.1, corners[0].x, 1e-9)
        assertEquals(0.2, corners[0].y, 1e-9)
        assertEquals(0.3, corners.map { it.y }.average(), 1e-9)
    }

    @Test fun cachedMeasurementExpiresEvenWhenCoordinatesRemainValid() {
        assertTrue(LandingVisionPolicy.isFresh(1100, 1000, true, 200))
        assertFalse(LandingVisionPolicy.isFresh(1201, 1000, true, 200))
        assertFalse(LandingVisionPolicy.isFresh(1000, 1100, true, 200))
        assertFalse(LandingVisionPolicy.isFresh(1000, 1000, false, 200))
    }

    @Test fun handoffRequiresHeightAlignmentAndStabilityTogether() {
        assertTrue(LandingVisionPolicy.canHandoff(0.3, 0.35, 0.02, 2.0, true, LandingLimits.NEW_DUAL))
        assertFalse(LandingVisionPolicy.canHandoff(0.8, 0.35, 0.02, 2.0, true, LandingLimits.NEW_DUAL))
        assertFalse(LandingVisionPolicy.canHandoff(0.3, 0.35, 0.20, 2.0, true, LandingLimits.NEW_DUAL))
        assertFalse(LandingVisionPolicy.canHandoff(0.3, 0.35, 0.02, 20.0, true, LandingLimits.NEW_DUAL))
        assertFalse(LandingVisionPolicy.canHandoff(0.3, 0.35, 0.02, 2.0, false, LandingLimits.NEW_DUAL))
        assertFalse(LandingVisionPolicy.canHandoff(Double.NaN, 0.35, 0.02, 2.0, true, LandingLimits.NEW_DUAL))
    }

    @Test fun configuredHandoffRejectsEveryDistanceAboveFiftyNineCentimeters() {
        val handoffDepth = DualMarkerLandingConfig.handoffDepthM!!
        assertTrue(LandingVisionPolicy.canHandoff(0.59, handoffDepth, 0.02, 1.0, true, LandingLimits.NEW_DUAL))
        assertFalse(LandingVisionPolicy.canHandoff(0.5901, handoffDepth, 0.02, 1.0, true, LandingLimits.NEW_DUAL))
        assertFalse(LandingVisionPolicy.canHandoff(0.69, handoffDepth, 0.02, 1.0, true, LandingLimits.NEW_DUAL))
    }

    @Test fun twoFpsAccumulatesStableFramesWhileOldMeasurementsCannotDriveControl() {
        var count = 0
        var previous = 0L
        repeat(10) { i ->
            val timestamp = 1000L + i * 500L
            count = LandingVisionPolicy.nextStableFrameCount(count, previous, timestamp, 10)
            assertTrue(LandingVisionPolicy.isFresh(timestamp + 50, timestamp, true, 200))
            assertFalse(LandingVisionPolicy.isFresh(timestamp + 250, timestamp, true, 200))
            assertTrue(LandingVisionPolicy.isFresh(timestamp + 250, timestamp, true, LandingVisionPolicy.MAX_FRAME_GAP_MS))
            previous = timestamp
        }
        assertEquals(10, count)
        assertEquals(1, LandingVisionPolicy.nextStableFrameCount(count, previous, previous + 1001, 10))
        assertEquals(count, LandingVisionPolicy.nextStableFrameCount(count, previous, previous, 10))
    }
}
