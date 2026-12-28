package com.example.msdksample

import kotlin.math.ceil
import kotlin.math.max

/**
 * Advisory indoor route budget only. No motion method or SDK dependency.
 * Positive result requires same-flight baseline, fresh route and aircraft data,
 * known ordinary return geometry, and no observed flight-controller protection.
 */
class ReturnBudgetState {
    enum class Kind { SUFFICIENT, INSUFFICIENT, UNKNOWN, PROTECTED }
    enum class Protection { IDLE, ACTIVE, UNKNOWN }
    data class Scope(val task: String, val run: Long, val route: Long)
    data class Route(val scope: Scope, val seq: Long, val flags: Int,
                     val totalMm: Long, val progressMm: Long, val returnMm: Long) {
        val remainingMm: Long get() = totalMm - progressMm
        val qualified: Boolean get() = (flags and 7) == 7
        val paused: Boolean get() = (flags and 8) != 0
    }
    data class Decision(val kind: Kind, val route: Route? = null, val currentPct: Int? = null,
                        val startPct: Int? = null, val neededPct: Double? = null)
    data class Guard(val epoch: Long, val mission: Int, val scope: Scope?)

    private var epoch = 0L
    private var mission = -1
    private var missionAt = -1L
    private var route: Route? = null
    private var routeAt = -1L
    private var scope: Scope? = null
    private var seq = 0L
    private var batteryAt = -1L
    private var batteryPct: Int? = null
    private var landPct: Int? = null
    private var protection = Protection.UNKNOWN
    private var protectionLatched = false
    private var preflight = false
    private var seed: Int? = null
    private var startPct: Int? = null

    fun invalidate() {
        epoch++
        mission = -1
        missionAt = -1L
        route = null
        routeAt = -1L
        scope = null
        seq = 0L
        batteryAt = -1L
        batteryPct = null
        landPct = null
        protection = Protection.UNKNOWN
        preflight = false
        seed = null
        startPct = null
        // Lost telemetry does not clear an observed protection; only explicit IDLE does.
    }

    fun observeMission(state: Int, now: Long) {
        if (missionAt >= 0 && !fresh(missionAt,now)) invalidate()
        if (mission != state) {
            epoch++
            if (state == 1) {
                // Only an observed preflight phase may seed a later flight.
                preflight = true; seed = null; startPct = null; scope = null; route = null; seq = 0L
            } else if (state !in setOf(2,3,5)) {
                preflight = false; seed = null; startPct = null
                scope = null; route = null; seq = 0L
            }
        }
        mission = state; missionAt = now
    }

    fun observeBattery(now: Long, percent: Int?, landing: Int?, flightProtection: Protection,
                       connected: Boolean) {
        if (!connected) { invalidate(); return }
        if (batteryAt >= 0 && now < batteryAt) return
        val pct=percent?.takeIf { it in 0..100 }
        if (flightProtection == Protection.ACTIVE) protectionLatched = true
        if (flightProtection == Protection.IDLE) protectionLatched = false
        val previous=batteryPct
        if (startPct != null && (pct == null || !fresh(batteryAt,now) || (previous != null && pct > previous+1))) {
            startPct = null // don't silently restore a lost/inconsistent baseline in flight
        }
        batteryPct = pct
        landPct = landing?.takeIf { it in 1..100 }
        protection = flightProtection
        batteryAt=now
        if (preflight && seed == null && mission == 1 && fresh(missionAt,now) &&
            pct != null && pct > 0) seed = pct
    }

    fun receive(bytes: ByteArray, now: Long): Boolean {
        // Reject malformed/old frames; malformed input cannot renew freshness.
        if (bytes.size !in 10..120) { route=null; return false }
        val s=String(bytes, Charsets.US_ASCII).split('|')
        if (s.size!=9 || s[0]!="1" || s.drop(2).any { it.isEmpty() || it.length>19 || !it.all { c -> c in '0'..'9' } }) {
            route=null; return false
        }
        val flags=s[5].toIntOrNull() ?: -1
        val n=s[4].toLongOrNull() ?: 0L
        if (n<=0 || flags !in 0..15) { route=null; return false }
        if (flags==0 && s[1]=="-") {
            // Do not discard a just-observed preflight seed while waiting for a route.
            if (scope!=null) {
                epoch++; startPct=null; preflight=false; seed=null
                scope=null; seq=0L
            }
            route=null; routeAt=now
            return true
        }
        if (!UUID.matches(s[1]) || (flags and 1)==0) { route=null; return false }
        val run=s[2].toLongOrNull() ?: 0L
        val rev=s[3].toLongOrNull() ?: 0L
        val total=s[6].toLongOrNull() ?: -1L
        val progress=s[7].toLongOrNull() ?: -1L
        val ret=s[8].toLongOrNull() ?: -1L
        if (run<=0 || rev<=0 || total !in 0L..MAX_MM || progress !in 0L..total || ret !in 0L..MAX_MM ||
            ((flags and 2)==0 && (total!=0L || progress!=0L || ret!=0L)) ||
            ((flags and 4)!=0 && (flags and 2)==0) || ((flags and 2)!=0 && total==0L)) {
            route=null; return false
        }
        val nextScope=Scope(s[1],run,rev)
        if (scope==nextScope && n<=seq) return false
        if (scope!=null && !fresh(routeAt,now)) {
            preflight=false; startPct=null; seed=null
        }
        if (scope!=nextScope) {
            val first=scope==null
            val mayBind=first && preflight && mission in setOf(2,3,5) && fresh(missionAt,now) && fresh(batteryAt,now)
            startPct=if (mayBind) seed else null
            preflight=false; seed=null
            scope=nextScope; epoch++
        }
        seq=n; routeAt=now
        route=Route(nextScope,n,flags,total,progress,ret)
        return true
    }

    fun guard(): Guard = Guard(epoch,mission,scope)
    fun sameGuard(guard: Guard): Boolean = guard==this.guard()

    fun estimate(now: Long): Decision {
        val r=route?.takeIf { fresh(routeAt,now) && (it.flags and 2)!=0 }
        val pct=batteryPct?.takeIf { fresh(batteryAt,now) }
        val start=startPct
        if (protectionLatched) return Decision(Kind.PROTECTED,r,pct,start)
        val land=landPct
        if (mission != 5 || !fresh(missionAt,now) || r==null || !r.qualified || !r.paused ||
            pct==null || start==null || start-pct<2 || r.progressMm<1000L ||
            land==null || protection!=Protection.IDLE) return Decision(Kind.UNKNOWN,r,pct,start)
        // Conservative heuristic, NOT a calibrated endurance model. Assume at
        // least one full observed outward expenditure for the reverse route,
        // scale up if the return geometry is longer, and reserve one additional
        // observed expenditure for uncertain turns/holds plus SDK landing.
        // One percentage point protects against integer SOC quantization.
        val observed=(start-pct+1).toDouble()
        val travel=ceil(observed * max(1.0,r.returnMm.toDouble()/r.progressMm.toDouble()))
        val needed=travel+observed+land
        if (!needed.isFinite()) return Decision(Kind.UNKNOWN,r,pct,start)
        return Decision(if (pct-1>needed) Kind.SUFFICIENT else Kind.INSUFFICIENT,r,pct,start,needed)
    }

    companion object {
        private val UUID=Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private const val MAX_MM=1_000_000_000L
        private const val FRESH_MS=2500L
        private fun fresh(at: Long, now: Long): Boolean = at>=0 && now>=at && now-at<=FRESH_MS
    }
}
