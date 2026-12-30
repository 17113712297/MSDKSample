package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

/** Exact four frames exported by the actual C++ encoder test on 2026-12-24.
 * File SHA-256 35d31ffbb507a617650f131114c05f931edfa7ab74f318d7a43eb491530ff239.
 * No DJI SDK, aircraft or ROS runtime is used in this test.
 */
class ReturnBudgetWireFixtureTest {
    private val fixtures=listOf(
        "aa9738317c30313233343536372d383961622d636465662d303132332d3435363738396162636465667c317c317c317c377c32303030307c307c3000",
        "aa9741317c30313233343536372d383961622d636465662d303132332d3435363738396162636465667c317c317c327c31357c32303030307c31303030307c313030303049",
        "aa9734317c30313233343536372d383961622d636465662d303132332d3435363738396162636465667c317c317c337c397c307c307c3002",
        "aa9711317c2d7c307c307c347c307c307c307c3004"
    ).map { hex -> hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }

    @Test fun nativeFramesRoundTripWithUnknownAndRevocation() {
        val assembler=DroneFrameAssembler()
        val state=ReturnBudgetState()
        state.observeMission(1,1000)
        state.observeBattery(1000,100,5,ReturnBudgetState.Protection.IDLE,true)
        state.observeMission(2,1500)
        state.observeBattery(1500,99,5,ReturnBudgetState.Protection.IDLE,true)
        state.observeMission(3,1600)
        fun accept(index: Int, at: Long) {
            val raw=fixtures[index]
            assertTrue(raw.size<=124)
            assertTrue(assembler.feed(raw.copyOfRange(0,3)).isEmpty())
            val frame=assembler.feed(raw.copyOfRange(3,raw.size)).single()
            assertEquals(DroneCommProtocol.CMD_RETURN_BUDGET,frame.cmd)
            assertTrue(state.receive(frame.payload,at))
        }
        accept(0,1700)
        state.observeMission(5,2000)
        state.observeBattery(2000,90,5,ReturnBudgetState.Protection.IDLE,true)
        accept(1,2001)
        assertEquals(ReturnBudgetState.Kind.SUFFICIENT,state.estimate(2002).kind)
        assertEquals(10000L,state.estimate(2002).route!!.remainingMm)
        accept(2,2200)
        assertEquals(ReturnBudgetState.Kind.SUFFICIENT,state.estimate(2201).kind)
        assertNull(state.estimate(2201).route)
        accept(3,2400)
        assertNull(state.estimate(2401).route)
    }

    @Test fun legacyStatusShapeAndReturnCommandAreUnchanged() {
        val assembler=DroneFrameAssembler()
        val old=DroneCommProtocol.encodePayload(DroneCommProtocol.CMD_MISSION_STATE, byteArrayOf(5,2,3,0))
        val parsed=assembler.feed(old+fixtures[0])
        assertEquals(2,parsed.size)
        val mission=DroneCommProtocol.parseMissionStatePayload(parsed[0].payload)!!
        assertEquals(5,mission.state)
        assertEquals(2,mission.wpIndex)
        assertEquals(3,mission.wpTotal)
        assertEquals(0x77.toByte(),DroneCommProtocol.encodeSimple(DroneCommProtocol.CMD_RETURN)[1])
        assertEquals(4,DroneCommProtocol.encodeSimple(DroneCommProtocol.CMD_RETURN).size)
    }

    @Test fun wrongChecksumDoesNotRenewBudget() {
        val corrupt=fixtures[1].copyOf()
        corrupt[corrupt.lastIndex]=(corrupt.last().toInt() xor 1).toByte()
        val assembler=DroneFrameAssembler()
        assertTrue(assembler.feed(corrupt).isEmpty())
    }
}
