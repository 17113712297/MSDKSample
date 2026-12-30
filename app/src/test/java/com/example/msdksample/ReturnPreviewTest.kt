package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

class ReturnPreviewTest {
    @Test fun previewFramesAreSeparateFromFlightCommandsAndBudget() {
        val assembler = DroneFrameAssembler()
        val expected = listOf(ReturnBudgetState.Kind.SUFFICIENT, ReturnBudgetState.Kind.INSUFFICIENT,
            ReturnBudgetState.Kind.UNKNOWN, ReturnBudgetState.Kind.PROTECTED, null)
        for (code in 1..5) {
            val frame = assembler.feed(byteArrayOf(0xAA.toByte(), 0x98.toByte(), 1,
                code.toByte(), (0x33 xor code).toByte())).single()
            assertEquals(DroneCommProtocol.CMD_RETURN_PREVIEW, frame.cmd)
            val preview = ReturnPreview.parse(frame.payload)!!
            assertEquals(expected[code-1], preview.decision()?.kind)
            assertEquals(code == 5, preview == ReturnPreview.RETURNING)
        }
        for (payload in listOf(byteArrayOf(), byteArrayOf(0), byteArrayOf(6), byteArrayOf(2,1))) {
            assertNull(ReturnPreview.parse(payload))
        }
    }

    @Test fun requiresKnownGroundedAircraftWithMotorsOff() {
        assertTrue(ReturnPreview.allowed(false, false))
        assertFalse(ReturnPreview.allowed(true, false))
        assertFalse(ReturnPreview.allowed(false, true))
        assertFalse(ReturnPreview.allowed(null, false))
        assertFalse(ReturnPreview.allowed(false, null))
    }
}
