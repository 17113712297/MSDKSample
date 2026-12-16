package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

class LandingVisionDiagnosticsTest {
    @Test fun summaryDistinguishesDecodedMarkersFromUsableAnchorsAndConfirmsElapsedCosts() {
        val confirmation = LandingDockSession.ConfirmationStatus(null, null, 0, 7, 0, 2, "本帧无有效位姿")
        val trace = LandingVisionDiagnostic(1, 15, "旧板等待可靠已知码", 1000, 1050, 1270,
            1920, 1080, 1280, 720, emptyList(), listOf(1, 2, 5, 12), listOf(1, 2, 5),
            false, false, 50, 160, 90, "anchorInliers=[]", confirmation)
        assertEquals(220L, trace.processingMs)
        assertEquals(270L, trace.frameAgeMs)
        assertEquals(50L, trace.queueMs)
        assertEquals(2, trace.anchorCount)
        assertTrue(trace.summary().contains("确认 0/10(最高7)"))
        assertTrue(trace.summary().contains("可用旧码 3/1"))
        assertTrue(trace.summary().contains("大码 2（非必需）"))
        assertTrue(trace.details().contains("legacyPose=false"))
        assertTrue(trace.details().contains("jointMs=90"))
    }

    @Test fun routineLogsAreBoundedAndNewTasksHaveIndependentFirstSnapshots() {
        val gate = LandingDiagnosticLogGate()
        assertTrue(gate.shouldLog(1, 1000))
        repeat(999) { assertFalse(gate.shouldLog(1, 1001L + it)) }
        assertTrue(gate.shouldLog(1, 2000))
        assertFalse(gate.shouldLog(1, 1500))
        assertTrue(gate.shouldLog(2, 2050))
        assertFalse(gate.shouldLog(2, 2050))
    }
}
