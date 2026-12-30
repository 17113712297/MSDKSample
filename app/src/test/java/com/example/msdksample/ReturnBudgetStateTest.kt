package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

class ReturnBudgetStateTest {
    private val task = "01234567-89ab-cdef-0123-456789abcdef"
    private fun frame(seq: Long, flags: Int=15, run: Int=1, total: Long=20000,
                      done: Long=10000, reverse: Long=10000) =
        "1|$task|$run|1|$seq|$flags|$total|$done|$reverse".toByteArray(Charsets.US_ASCII)

    private fun ready(current: Int, start: Int=100): ReturnBudgetState {
        val s=ReturnBudgetState()
        s.observeMission(1,1000)
        s.observeBattery(1000,start,5,ReturnBudgetState.Protection.IDLE,true)
        s.observeMission(2,2000)
        s.observeBattery(2000,start-1,5,ReturnBudgetState.Protection.IDLE,true)
        s.observeMission(3,3000)
        s.observeBattery(3000,start-3,5,ReturnBudgetState.Protection.IDLE,true)
        s.receive(frame(1,flags=7,done=0,reverse=0),3001)
        s.observeMission(5,4000)
        s.receive(frame(2),4001)
        s.observeBattery(4001,current,5,ReturnBudgetState.Protection.IDLE,true)
        return s
    }
    @Test fun sameMissionWithReserveCanBeEstimated() {
        val d=ready(90).estimate(4002)
        assertEquals(ReturnBudgetState.Kind.SUFFICIENT,d.kind)
        assertEquals(20000L,d.route!!.totalMm)
        assertEquals(10000L,d.route!!.remainingMm)
        assertTrue(d.neededPct!!>10.0)
        assertTrue(d.canSendImmediately)
    }
    @Test fun insufficientDistinctFromMissing() {
        assertEquals(ReturnBudgetState.Kind.INSUFFICIENT,ready(30).estimate(4002).kind)
        val s=ready(90)
        assertEquals(ReturnBudgetState.Kind.UNKNOWN,s.estimate(8000).kind)
    }
    @Test fun fixedReserveDoesNotScaleWithDistanceOrLandingEstimate() {
        val s=ready(90)
        assertEquals(20.0,s.estimate(4002).neededPct!!,0.0)
        s.receive(frame(3,reverse=15000),4003)
        s.observeBattery(4004,90,8,ReturnBudgetState.Protection.IDLE,true)
        assertEquals(20.0,s.estimate(4005).neededPct!!,0.0)
    }
    @Test fun equalityIsInsufficientAndOnePointAboveIsSufficient() {
        val equal=ready(55).estimate(4002)
        assertEquals(55.0,equal.neededPct!!,0.0)
        assertEquals(ReturnBudgetState.Kind.INSUFFICIENT,equal.kind)
        assertEquals(ReturnBudgetState.Kind.INSUFFICIENT,ready(54).estimate(4002).kind)
        assertEquals(ReturnBudgetState.Kind.SUFFICIENT,ready(55,start=99).estimate(4002).kind)
        val s=ready(55)
        s.observeBattery(4003,55,5,ReturnBudgetState.Protection.ACTIVE,true)
        assertEquals(ReturnBudgetState.Kind.PROTECTED,s.estimate(4004).kind)
    }
    @Test fun landingOrProtectionDataAreNotNeededForArithmetic() {
        val s=ready(90)
        s.observeBattery(4003,90,null,ReturnBudgetState.Protection.IDLE,true)
        assertEquals(ReturnBudgetState.Kind.SUFFICIENT,s.estimate(4004).kind)
        s.observeBattery(4005,90,5,ReturnBudgetState.Protection.UNKNOWN,true)
        assertEquals(ReturnBudgetState.Kind.SUFFICIENT,s.estimate(4006).kind)
    }
    @Test fun oneOrZeroPercentUsedAndNoRouteStillHaveAnEstimate() {
        val s=ReturnBudgetState()
        s.observeMission(1,1000)
        s.observeBattery(1000,80,5,ReturnBudgetState.Protection.IDLE,true)
        s.observeMission(2,1500)
        s.observeMission(5,2000)
        assertEquals(10.0,s.estimate(2000).neededPct!!,0.0)
        s.observeBattery(2100,79,null,ReturnBudgetState.Protection.UNKNOWN,true)
        val result=s.estimate(2100)
        assertNull(result.route)
        assertFalse(result.canSendImmediately)
        assertTrue(result.needsConfirmation)
        assertEquals(11.0,result.neededPct!!,0.0)
        assertEquals(ReturnBudgetState.Kind.SUFFICIENT,result.kind)
        s.receive(frame(1,done=100,reverse=100),2150)
        assertEquals(11.0,s.estimate(2200).neededPct!!,0.0)
    }
    @Test fun failedSampleCanRecoverWithoutLosingStart() {
        val s=ready(90)
        s.observeBattery(4002,null,5,ReturnBudgetState.Protection.IDLE,true)
        assertEquals(ReturnBudgetState.Kind.UNKNOWN,s.estimate(4003).kind)
        s.observeBattery(4004,89,5,ReturnBudgetState.Protection.IDLE,true)
        assertEquals(21.0,s.estimate(4005).neededPct!!,0.0)
    }
    @Test fun staleDistanceDoesNotInvalidateFreshBattery() {
        val s=ready(90)
        s.observeMission(5,5900)
        s.observeBattery(5900,89,5,ReturnBudgetState.Protection.IDLE,true)
        val d=s.estimate(6700)
        assertNull(d.route)
        assertEquals(21.0,d.neededPct!!,0.0)
    }
    @Test fun displayDistancesDoNotQualifyAnUnverifiedReturn() {
        val s=ready(90)
        s.receive(frame(3,flags=11),4003)
        val d=s.estimate(4004)
        assertEquals(10000L,d.route!!.progressMm)
        assertEquals(20.0,d.neededPct!!,0.0)
        assertFalse(d.canSendImmediately)
        assertTrue(d.needsConfirmation)
        s.receive(frame(4,flags=11,total=0,done=0,reverse=0),4005)
        assertEquals(0L,s.estimate(4006).route!!.progressMm)
        s.observeBattery(4007,90,5,ReturnBudgetState.Protection.ACTIVE,true)
        val protected=s.estimate(4008)
        assertEquals(ReturnBudgetState.Kind.PROTECTED,protected.kind)
        assertFalse(protected.canSendImmediately)
        assertFalse(protected.needsConfirmation)
        assertEquals(20.0,protected.neededPct!!,0.0)
    }
    @Test fun dataCollectionDuringSameFlightDoesNotEraseBatteryReading() {
        val s=ready(90)
        s.observeMission(DroneCommProtocol.MissionState.DATA_COLLECTION,4100)
        s.observeMission(DroneCommProtocol.MissionState.CRUISE,4200)
        s.observeMission(DroneCommProtocol.MissionState.PAUSED,4300)
        val d=s.estimate(4301)
        assertEquals(10,d.consumedPct)
        assertEquals(20.0,d.neededPct!!,0.0)
        assertTrue(d.needsConfirmation)
    }
    @Test fun confirmedGuardExpiresOnMissionOrRouteChange() {
        val s=ready(90)
        val g=s.guard()
        assertTrue(s.sameGuard(g))
        s.observeMission(3,4004)
        assertFalse(s.sameGuard(g))
        val t=ready(90); val h=t.guard()
        t.receive(frame(3,run=2),4003)
        assertFalse(t.sameGuard(h))
    }
    @Test fun noBaselineOnAppRestart() {
        val s=ReturnBudgetState()
        s.observeMission(5,4000); s.receive(frame(1),4001)
        s.observeBattery(4001,90,5,ReturnBudgetState.Protection.IDLE,true)
        assertEquals(ReturnBudgetState.Kind.UNKNOWN,s.estimate(4002).kind)
    }
    @Test fun newTaskRevokesBaselineButInvalidProgressOnlyHidesDistances() {
        val s=ready(90)
        s.receive(frame(3,run=2),4003)
        assertEquals(ReturnBudgetState.Kind.UNKNOWN,s.estimate(4004).kind)
        val t=ready(90)
        t.receive(frame(3,done=50000),4003)
        assertNull(t.estimate(4004).route)
        assertEquals(ReturnBudgetState.Kind.SUFFICIENT,t.estimate(4004).kind)
    }
    @Test fun protectionOverridesEvenWhenRoutePredictsSufficient() {
        val s=ready(90)
        s.observeBattery(4003,90,5,ReturnBudgetState.Protection.ACTIVE,true)
        assertEquals(ReturnBudgetState.Kind.PROTECTED,s.estimate(4004).kind)
    }
    @Test fun duplicateDoesNotRenewLeaseAndReconnectInvalidatesBaseline() {
        val s=ready(90)
        assertFalse(s.receive(frame(2),7000))
        assertEquals(ReturnBudgetState.Kind.UNKNOWN,s.estimate(8000).kind)
        val t=ready(90); t.invalidate()
        t.receive(frame(3),4005); t.observeMission(5,4005)
        t.observeBattery(4005,90,5,ReturnBudgetState.Protection.IDLE,true)
        assertEquals(ReturnBudgetState.Kind.UNKNOWN,t.estimate(4006).kind)
    }
}
