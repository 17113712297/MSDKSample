package com.example.msdksample

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WaypointPitchProtocolTest {
    @Test fun recordPitchUsesLittleEndianFloat() {
        val frame = DroneCommProtocol.encodeRecordWaypoint(-37.5f)
        assertEquals(DroneCommProtocol.CMD_RECORD_WAYPOINT, frame[1])
        assertEquals(4, frame[2].toInt())
        assertEquals(-37.5f, ByteBuffer.wrap(frame, 3, 4).order(ByteOrder.LITTLE_ENDIAN).float)
    }

    @Test fun stopEventSupportsPitchAndLegacyPayload() {
        val modern = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(2).putShort(7).putInt(42).put(1).putFloat(-60f).array()
        val request = DroneCommProtocol.parseWpArrivedPayload(modern)!!
        assertEquals(2, request.stopNumber)
        assertEquals(7, request.wpIndex)
        assertEquals(42, request.sequence)
        assertEquals(-60f, request.targetPitch)

        val legacy = DroneCommProtocol.parseWpArrivedPayload(byteArrayOf(2, 0, 7, 0))!!
        assertEquals(0, legacy.sequence)
        assertNull(legacy.targetPitch)
    }

    @Test fun overrideAndCompletionUseExpectedWireShapes() {
        val policy = DroneCommProtocol.encodeCruisePitchPolicy(true, -45f)
        assertEquals(DroneCommProtocol.CMD_CRUISE_PITCH_POLICY, policy[1])
        assertEquals(1, policy[3].toInt())
        assertEquals(-45f, ByteBuffer.wrap(policy, 4, 4).order(ByteOrder.LITTLE_ENDIAN).float)
        val done = DroneCommProtocol.encodeWaypointActionDone(0x12345678)
        assertEquals(DroneCommProtocol.CMD_WP_ACTION_DONE, done[1])
        assertTrue(done.sliceArray(3..6).contentEquals(byteArrayOf(0x78, 0x56, 0x34, 0x12)))
    }
    @Test fun markedWaypointUsesOneMarkerThenLittleEndianPitch() {
        for (marker in listOf(1, 2)) {
            val frame = DroneCommProtocol.decode(DroneCommProtocol.encodeMarkedWaypoint(marker, -37.5f))
            assertTrue(frame.valid)
            assertEquals(0x41.toByte(), frame.cmd)
            assertEquals(5, frame.payload.size)
            assertEquals(marker.toByte(), frame.payload[0])
            assertEquals(-37.5f, ByteBuffer.wrap(frame.payload, 1, 4).order(ByteOrder.LITTLE_ENDIAN).float)
            val fallback = DroneCommProtocol.decode(DroneCommProtocol.encodeMarkedWaypoint(marker, null))
            assertTrue(fallback.payload.contentEquals(byteArrayOf(marker.toByte())))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun markedWaypointRejectsUnknownMarker() {
        DroneCommProtocol.encodeMarkedWaypoint(3, null)
    }

    @Test fun avoidanceReadAndWriteUseEmptyPayloadOrExactlyThreeAsciiDigits() {
        val read = DroneCommProtocol.decode(DroneCommProtocol.encodeSimple(DroneCommProtocol.CMD_AVOIDANCE_MODES))
        assertEquals(0x7B.toByte(), read.cmd)
        assertTrue(read.payload.isEmpty())
        val write = DroneCommProtocol.decode(DroneCommProtocol.encodeAvoidanceModes("210"))
        assertEquals(0x7B.toByte(), write.cmd)
        assertTrue(write.payload.contentEquals(byteArrayOf(0x32, 0x31, 0x30)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun avoidanceWriteRejectsDetourOnDescent() {
        DroneCommProtocol.encodeAvoidanceModes("012")
    }

    @Test fun avoidanceResponseAcceptsOnlyExactValidValues() {
        assertEquals("201", DroneCommProtocol.parseAvoidanceModesResponse("avoidance_modes=201"))
        for (raw in listOf("avoidance_modes=012", "avoidance_modes=error", "avoidance_modes=101|a=x", "avoidance_modes=11", "avoidance_modes=101\n")) {
            assertNull(DroneCommProtocol.parseAvoidanceModesResponse(raw))
        }
    }
    @Test fun avoidanceSaveWaitsForAckAndMatchingReadbackInEitherOrder() {
        for (responseFirst in listOf(true, false)) {
            val state = AvoidanceModesState()
            assertTrue(state.beginRead())
            state.onResponse("avoidance_modes=110")
            state.onAck(true)
            assertTrue(state.beginSave("201"))
            if (responseFirst) state.onResponse("avoidance_modes=201") else state.onAck(true)
            assertTrue(state.isBusy)
            assertEquals("110", state.modes)
            if (responseFirst) state.onAck(true) else state.onResponse("avoidance_modes=201")
            assertEquals(AvoidanceModesState.Status.SAVED, state.status)
            assertEquals("201", state.modes)
        }
    }

    @Test fun avoidanceFailureAndTimeoutNeverConfirmSubmittedValues() {
        val state = AvoidanceModesState()
        state.beginRead()
        state.onResponse("avoidance_modes=110")
        state.onAck(true)
        state.beginSave("201")
        state.onAck(false)
        state.onResponse("avoidance_modes=error")
        assertEquals(AvoidanceModesState.Status.ERROR, state.status)
        assertEquals("110", state.modes)
        state.beginSave("201")
        state.onResponse("avoidance_modes=error")
        state.onAck(false)
        assertEquals(AvoidanceModesState.Status.ERROR, state.status)
        state.beginSave("201")
        state.onAck(true)
        state.onTimeout()
        assertEquals(AvoidanceModesState.Status.ERROR, state.status)
        assertEquals("110", state.modes)
        state.beginRead()
        state.onTimeout()
        assertEquals(AvoidanceModesState.Status.UNAVAILABLE, state.status)
    }

    @Test fun avoidanceMismatchedReadbackAndConcurrentRequestsAreRejected() {
        val state = AvoidanceModesState()
        state.beginSave("201")
        assertTrue(!state.beginRead())
        assertTrue(!state.beginSave("110"))
        state.onResponse("avoidance_modes=110")
        state.onAck(true)
        assertEquals(AvoidanceModesState.Status.ERROR, state.status)
        assertNull(state.modes)
    }
    @Test fun avoidanceReadConsumesItsAckBeforeAllowingNextSave() {
        for (responseFirst in listOf(true, false)) {
            val state = AvoidanceModesState()
            assertTrue(state.beginRead())
            if (responseFirst) state.onResponse("avoidance_modes=110") else state.onAck(true)
            assertTrue(state.isBusy)
            assertNull(state.modes)
            assertTrue(!state.beginSave("201"))
            if (responseFirst) state.onAck(true) else state.onResponse("avoidance_modes=110")
            assertEquals(AvoidanceModesState.Status.READY, state.status)
            assertEquals("110", state.modes)
            assertTrue(state.beginSave("201"))
            state.onResponse("avoidance_modes=201")
            assertTrue(state.isBusy)
            assertEquals("110", state.modes)
            state.onAck(true)
            assertEquals(AvoidanceModesState.Status.SAVED, state.status)
            assertEquals("201", state.modes)
        }
    }

    @Test fun avoidanceErrorResponseAndFailureAckAreConsumedBeforeRetryInEitherOrder() {
        for (responseFirst in listOf(true, false)) {
            val state = AvoidanceModesState()
            assertTrue(state.beginSave("201"))
            if (responseFirst) state.onResponse("avoidance_modes=error") else state.onAck(false)
            assertTrue(state.isBusy)
            assertTrue(!state.beginRead())
            assertTrue(!state.beginSave("110"))
            if (responseFirst) state.onAck(false) else state.onResponse("avoidance_modes=error")
            assertEquals(AvoidanceModesState.Status.ERROR, state.status)
            assertNull(state.modes)
            assertTrue(state.beginSave("110"))
            state.onResponse("avoidance_modes=110")
            assertTrue(state.isBusy)
            state.onAck(true)
            assertEquals(AvoidanceModesState.Status.SAVED, state.status)
            assertEquals("110", state.modes)
        }
    }

    @Test fun avoidanceFailureAckWithoutResponseFallsBackAfterTimeout() {
        val state = AvoidanceModesState()
        state.beginRead()
        state.onAck(false)
        assertTrue(state.isBusy)
        state.onTimeout()
        assertEquals(AvoidanceModesState.Status.UNAVAILABLE, state.status)
        state.beginSave("201")
        state.onAck(false)
        assertTrue(state.isBusy)
        state.onTimeout()
        assertEquals(AvoidanceModesState.Status.ERROR, state.status)
        assertNull(state.modes)
    }
    @Test fun avoidanceIgnoresIdleDuplicatesWithoutRequestingUiRefresh() {
        val state = AvoidanceModesState()
        state.beginRead()
        state.onAck(true)
        state.onResponse("avoidance_modes=110")
        assertEquals(AvoidanceModesState.Status.READY, state.status)
        assertEquals(false, state.onAck(true))
        assertEquals(false, state.onResponse("avoidance_modes=110"))
        assertEquals("110", state.modes)
    }
}
