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

    @Test fun previewUsesSameBatteryCalculationWithoutAuthorizingMotion() {
        val d = ReturnPreview.INSUFFICIENT.decision()!!
        assertEquals(40, d.consumedPct)
        assertEquals(50.0, d.neededPct!!, 0.0)
        assertEquals(d.route!!.progressMm, d.route!!.returnMm)
        assertNull(ReturnPreview.UNKNOWN.decision()!!.neededPct)
        assertEquals(75.0, ReturnPreview.PROTECTED.decision()!!.neededPct!!, 0.0)
        assertTrue((1..5).none { ReturnPreview.parse(byteArrayOf(it.toByte()))!!.decision()?.canSendImmediately == true })
    }

    @Test fun customRoutePreviewUsesRealBudgetAndNeverAuthorizesMotion() {
        val raw = byteArrayOf(0xaa.toByte(), 0x98.toByte(), 11, 6, 80, 40,
            0x68, 0x42, 0, 0, 0x88.toByte(), 0x13, 0, 0, 246.toByte())
        val frame = DroneFrameAssembler().feed(raw).single()
        assertEquals(DroneCommProtocol.CMD_RETURN_PREVIEW, frame.cmd)
        val d = ReturnPreview.parse(frame.payload)!!.decision()!!
        assertEquals(17000L, d.route!!.totalMm)
        assertEquals(5000L, d.route!!.progressMm)
        assertEquals(5000L, d.route!!.returnMm)
        assertEquals(50.0, d.neededPct!!, 0.0)
        assertEquals(ReturnBudgetState.Kind.INSUFFICIENT, d.kind)
        assertFalse(d.canSendImmediately)
        frame.payload[2] = 45
        assertEquals(ReturnBudgetState.Kind.INSUFFICIENT, ReturnPreview.parse(frame.payload)!!.decision()!!.kind)
        frame.payload[2] = 46
        val enough = ReturnPreview.parse(frame.payload)!!.decision()!!
        assertEquals(ReturnBudgetState.Kind.SUFFICIENT, enough.kind)
        assertFalse(enough.canSendImmediately)
    }

    @Test fun rejectInvalidPreviewData() {
        val p = byteArrayOf(6,80,40,10,0,0,0,1,0,0,0)
        for ((index, value) in listOf(0 to 7, 1 to 0, 1 to 101, 2 to 81, 6 to 255, 7 to 11)) {
            assertNull(ReturnPreview.parse(p.copyOf().apply { this[index] = value.toByte() }))
        }
        assertNull(ReturnPreview.parse(p.copyOf(10)))
        assertNull(ReturnPreview.parse(p.copyOf(12)))
    }

    @Test fun requiresKnownGroundedAircraftWithMotorsOff() {
        assertTrue(ReturnPreview.allowed(false, false))
        assertFalse(ReturnPreview.allowed(true, false))
        assertFalse(ReturnPreview.allowed(false, true))
        assertFalse(ReturnPreview.allowed(null, false))
        assertFalse(ReturnPreview.allowed(false, null))
    }
}
