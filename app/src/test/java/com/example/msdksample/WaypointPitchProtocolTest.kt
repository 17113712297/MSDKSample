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
}
