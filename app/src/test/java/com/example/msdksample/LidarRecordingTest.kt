package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

class LidarRecordingTest {
    @Test fun utf8AndDefaultName() {
        for (name in listOf("测试 01.bag", "")) {
            val frame = DroneCommProtocol.decode(DroneCommProtocol.encodeLidarRecord(42, "start|$name"))
            assertEquals(0x7D.toByte(), frame.cmd)
            assertEquals("42|start|$name", String(frame.payload, Charsets.UTF_8))
        }
    }

    @Test fun ignoresOldAndUnknownReplies() {
        assertNull(LidarRecording.parse("bag=41|saved|old.bag", 42))
        assertNull(LidarRecording.parse("bag=42|unknown|", 42))
        assertNull(LidarRecording.parse("bag=42|saved|", 42))
    }

    @Test fun timeoutDistinguishesMissingAndRejectedRequests() {
        assertTrue(LidarRecording.timeoutMessage(null).contains("0x7D"))
        assertTrue(LidarRecording.timeoutMessage(false).contains("拒绝"))
        assertTrue(LidarRecording.timeoutMessage(true).contains("缺少录制状态"))
    }

    @Test fun locksNameUntilFileIsSaved() {
        for (state in listOf("starting", "recording", "stopping")) {
            assertFalse(LidarRecording.parse("bag=42|$state|测试_1.bag", 42)!!.editable)
        }
        val saved = LidarRecording.parse("bag=42|saved|测试_1.bag", 42)!!
        assertTrue(saved.editable)
        assertEquals("测试_1.bag", saved.detail)
    }
}
