package com.example.msdksample

import com.example.msdksample.CollectSessionState.Phase
import org.junit.Assert.*
import org.junit.Test

class CollectSessionStateTest {
    @Test fun confirmedEarlyStopRequiresActiveSessionAndNoGeneration() {
        val session = CollectSessionState()
        assertFalse(session.requestStop(1, allowIncomplete = true))
        session.acceptStart()
        assertTrue(session.canFinish)
        assertTrue(session.requestStop(2, allowIncomplete = true))
        assertFalse(session.requestStop(3, allowIncomplete = true))
        session.acknowledgeStop(false)
        assertTrue(session.beginGeneration(Phase.MAP_2D_DONE))
        assertFalse(session.canFinish)
        assertFalse(session.requestStop(4, allowIncomplete = true))
        session.acceptGenerated(Phase.MAP_2D_DONE)
        assertTrue(session.canFinish)
        assertFalse(session.requestStop(5))
        assertTrue(session.requestStop(6, allowIncomplete = true))
        session.acknowledgeStop(true)
        assertFalse(session.isCollecting)
    }

    @Test fun pixelShortcutRequiresMapSuccessAndUnlocksAfterPixelFailure() {
        val session = CollectSessionState()
        session.acceptStart()
        assertFalse(session.canGeneratePixels)
        assertTrue(session.beginGeneration(Phase.MAP_2D_DONE))
        assertFalse(session.canGeneratePixels)
        session.failGeneration()
        assertFalse(session.canGeneratePixels)
        assertTrue(session.beginGeneration(Phase.MAP_2D_DONE))
        assertTrue(session.acceptGenerated(Phase.MAP_2D_DONE))
        assertTrue(session.canGeneratePixels)
        assertTrue(session.beginGeneration(Phase.PIXEL_DONE))
        assertFalse(session.canGeneratePixels)
        session.failGeneration()
        assertTrue(session.canGeneratePixels)
        assertTrue(session.requestStop(100, allowIncomplete = true))
        assertFalse(session.canGeneratePixels)
    }

    @Test fun cannotSkipMapOrPixels() {
        val session = CollectSessionState()
        session.acceptStart()
        assertFalse(session.requestStop(100))
        assertFalse(session.acceptGenerated(Phase.PIXEL_DONE))
        assertFalse(session.beginGeneration(Phase.PIXEL_DONE))
        assertTrue(session.beginGeneration(Phase.MAP_2D_DONE))
        assertTrue(session.acceptGenerated(Phase.MAP_2D_DONE))
        assertFalse(session.requestStop(200))
    }

    @Test fun idleSessionDoesNotAcceptStopOrGeneratedResults() {
        val session = CollectSessionState()
        assertFalse(session.isCollecting)
        assertFalse(session.stopPending)
        assertFalse(session.requestStop(100))
        assertFalse(session.acceptGenerated(Phase.MAP_2D_DONE))
        assertFalse(session.acceptGenerated(Phase.PIXEL_DONE))
        assertEquals(Phase.IDLE, session.phase)
    }

    private fun CollectSessionState.completeGeneration() {
        acceptStart()
        assertTrue(beginGeneration(Phase.MAP_2D_DONE))
        assertTrue(acceptGenerated(Phase.MAP_2D_DONE))
        assertTrue(beginGeneration(Phase.PIXEL_DONE))
        assertTrue(acceptGenerated(Phase.PIXEL_DONE))
    }

    @Test fun changingInputRequiresFreshMapAndPixels() {
        val session = CollectSessionState()
        session.completeGeneration()
        session.invalidateGenerated()
        assertFalse(session.canGeneratePixels)
        assertTrue(session.canFinish)
        assertFalse(session.requestStop(100))
        assertTrue(session.beginGeneration(Phase.MAP_2D_DONE))
    }

    @Test fun failedRegenerationInvalidatesPreviousSuccessAndAllowsRetry() {
        val session = CollectSessionState()
        session.completeGeneration()
        assertTrue(session.beginGeneration(Phase.MAP_2D_DONE))
        assertFalse(session.beginGeneration(Phase.MAP_2D_DONE))
        assertFalse(session.acceptGenerated(Phase.PIXEL_DONE))
        session.failGeneration()
        assertFalse(session.requestStop(100))
        assertFalse(session.beginGeneration(Phase.PIXEL_DONE))
        assertTrue(session.beginGeneration(Phase.MAP_2D_DONE))
        assertTrue(session.acceptGenerated(Phase.MAP_2D_DONE))
        assertTrue(session.beginGeneration(Phase.PIXEL_DONE))
        session.failGeneration()
        assertFalse(session.requestStop(200))
        assertTrue(session.beginGeneration(Phase.PIXEL_DONE))
    }

    @Test fun stopRequestKeepsCompletedSessionActive() {
        val session = CollectSessionState()
        session.completeGeneration()
        assertEquals(Phase.PIXEL_DONE, session.phase)
        assertTrue(session.isCollecting)
        assertTrue(session.requestStop(100))
        assertTrue(session.stopPending)
        assertTrue(session.isCollecting)
        assertEquals(Phase.PIXEL_DONE, session.phase)
    }

    @Test fun repeatedStopDoesNotReplaceOriginalDeadline() {
        val session = CollectSessionState()
        session.completeGeneration()
        assertTrue(session.requestStop(100))
        assertFalse(session.requestStop(9_000))
        assertTrue(session.expireStop(10_100))
        assertFalse(session.stopPending)
    }

    @Test fun acceptedStopClearsSessionAndItsPendingRequest() {
        val session = CollectSessionState()
        session.completeGeneration()
        session.requestStop(100)
        session.acknowledgeStop(true)
        assertEquals(Phase.IDLE, session.phase)
        assertFalse(session.isCollecting)
        assertFalse(session.stopPending)
        assertFalse(session.expireStop(20_000))
    }

    @Test fun rejectedStopKeepsCurrentPhaseAndAllowsRetry() {
        val session = CollectSessionState()
        session.completeGeneration()
        session.requestStop(100)
        session.acknowledgeStop(false)
        assertTrue(session.isCollecting)
        assertEquals(Phase.PIXEL_DONE, session.phase)
        assertFalse(session.stopPending)
        assertTrue(session.requestStop(200))
    }

    @Test fun timeoutKeepsSessionActiveAndUnlocksRetryAtTenSeconds() {
        val session = CollectSessionState()
        session.completeGeneration()
        session.requestStop(100)
        assertFalse(session.expireStop(10_099))
        assertTrue(session.stopPending)
        assertTrue(session.expireStop(10_100))
        assertTrue(session.isCollecting)
        assertFalse(session.stopPending)
        assertTrue(session.requestStop(10_101))
    }

    @Test fun lateStopSuccessAfterTimeoutStillEndsConfirmedSession() {
        val session = CollectSessionState()
        session.completeGeneration()
        session.requestStop(100)
        session.expireStop(10_100)
        session.acknowledgeStop(true)
        assertFalse(session.isCollecting)
        assertEquals(Phase.IDLE, session.phase)
    }

    @Test fun generatedResultsKeepActiveSessionAndCannotResurrectStoppedSession() {
        val session = CollectSessionState()
        session.completeGeneration()
        assertTrue(session.isCollecting)
        session.requestStop(100)
        assertFalse(session.beginGeneration(Phase.MAP_2D_DONE))
        assertTrue(session.stopPending)
        session.acknowledgeStop(true)
        assertFalse(session.acceptGenerated(Phase.MAP_2D_DONE))
        assertFalse(session.acceptGenerated(Phase.PIXEL_DONE))
        assertFalse(session.isCollecting)
    }
}
