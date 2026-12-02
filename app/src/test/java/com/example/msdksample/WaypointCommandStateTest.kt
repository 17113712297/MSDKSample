package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

class WaypointCommandStateTest {
    @Test fun recordBlocksEveryMutationBeforeGimbalReadCompletes() {
        val state = WaypointCommandState()
        val token = state.begin(0x41, 100)!!
        assertTrue(state.blocked)
        assertFalse(state.canFinish)
        for (cmd in listOf(0x41, 0x42, 0x43)) assertNull(state.begin(cmd, 101))
        assertFalse(state.onAck(0x41, true))
        assertTrue(state.markSent(token, 200))
        assertTrue(state.onAck(0x41, true))
        assertFalse(state.blocked)
        assertTrue(state.canFinish)
        assertEquals(WaypointCommandState.Result.RECORDED, state.result)
    }

    @Test fun onlyMatchingSaveAckConfirmsYamlWasSaved() {
        val state = WaypointCommandState()
        val token = state.begin(0x42, 100)!!
        state.markSent(token, 100)
        assertFalse(state.onAck(0x41, true))
        assertFalse(state.onAck(0x43, true))
        assertTrue(state.blocked)
        assertNotEquals(WaypointCommandState.Result.SAVED, state.result)
        assertTrue(state.onAck(0x42, true))
        assertEquals(WaypointCommandState.Result.SAVED, state.result)
        assertFalse(state.blocked)
        assertFalse(state.onAck(0x42, true))
    }

    @Test fun prepareTimeoutReleasesLockAndRejectsLateGimbalCallback() {
        val state = WaypointCommandState()
        val oldToken = state.begin(0x41, 100)!!
        assertFalse(state.expire(100 + WaypointCommandState.TIMEOUT_MS - 1))
        assertTrue(state.expire(100 + WaypointCommandState.TIMEOUT_MS))
        assertFalse(state.blocked)
        assertEquals(WaypointCommandState.Result.PREPARE_FAILED, state.result)
        val newToken = state.begin(0x41, 20_000)!!
        assertFalse(state.markSent(oldToken, 20_001))
        assertFalse(state.cancelPreparation(oldToken))
        assertTrue(state.markSent(newToken, 20_002))
        assertFalse(state.markSent(newToken, 20_003))
    }

    @Test fun sentTimeoutKeepsOperationsBlockedAndDoesNotResendUntilLateAck() {
        val state = WaypointCommandState()
        val token = state.begin(0x41, 100)!!
        state.markSent(token, 200)
        assertTrue(state.expire(200 + WaypointCommandState.TIMEOUT_MS))
        assertEquals(WaypointCommandState.Result.UNCONFIRMED, state.result)
        assertTrue(state.blocked)
        assertFalse(state.canFinish)
        for (cmd in listOf(0x41, 0x42, 0x43)) assertNull(state.begin(cmd, 20_000))
        assertFalse(state.markSent(token, 20_000))
        assertFalse(state.expire(20_000))
        assertFalse(state.onAck(0x42, true))
        assertTrue(state.onAck(0x41, true))
        assertTrue(state.lateAck)
        assertEquals(WaypointCommandState.Result.RECORDED, state.result)
        assertFalse(state.blocked)
    }

    @Test fun negativeAckAndLocalReadFailureReleaseOnlyTheirOwnRequest() {
        val state = WaypointCommandState()
        val token = state.begin(0x41, 100)!!
        assertTrue(state.cancelPreparation(token))
        assertEquals(WaypointCommandState.Result.PREPARE_FAILED, state.result)
        assertFalse(state.blocked)
        val save = state.begin(0x42, 200)!!
        state.markSent(save, 200)
        assertTrue(state.onAck(0x42, false))
        assertEquals(WaypointCommandState.Result.FAILED, state.result)
        assertFalse(state.blocked)
        assertFalse(state.lateAck)
    }

    @Test fun clearIsSerializedAndLateSaveSuccessRequiresActualSaveAck() {
        val state = WaypointCommandState()
        val clear = state.begin(0x43, 100)!!
        state.markSent(clear, 100)
        assertNull(state.begin(0x41, 101))
        assertTrue(state.onAck(0x43, true))
        assertEquals(WaypointCommandState.Result.CLEARED, state.result)
        val save = state.begin(0x42, 200)!!
        state.markSent(save, 200)
        state.expire(200 + WaypointCommandState.TIMEOUT_MS)
        assertNotEquals(WaypointCommandState.Result.SAVED, state.result)
        assertTrue(state.onAck(0x42, true))
        assertEquals(WaypointCommandState.Result.SAVED, state.result)
        assertTrue(state.lateAck)
    }
}
