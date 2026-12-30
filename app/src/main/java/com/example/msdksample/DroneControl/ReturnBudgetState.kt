package com.example.msdksample

/**
 * Advisory indoor route budget only. No motion method or SDK dependency.
 * Battery arithmetic is independent of distance. Only the one-click path
 * requires a fresh, qualified route and the original flight checks.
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
                        val startPct: Int? = null, val canSendImmediately: Boolean = false) {
        val consumedPct: Int? get() = if (startPct != null && currentPct != null && currentPct <= startPct)
            startPct - currentPct else null
        val neededPct: Double? get() = consumedPct?.let { it + 10.0 }
        val needsConfirmation: Boolean get() = kind != Kind.PROTECTED && !canSendImmediately
    }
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
    private var boundForReturn = false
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
        boundForReturn = false
        startPct = null
        // Lost telemetry does not clear an observed protection; only explicit IDLE does.
    }

    fun observeMission(state: Int, now: Long) {
        if (missionAt >= 0 && !fresh(missionAt,now)) {
            epoch++
            boundForReturn = false
            preflight = false
        }
        if (mission != state) {
            epoch++
            if (state == 1) {
                // Only an observed preflight phase may seed a later flight.
                preflight = true; boundForReturn = false; startPct = null; scope = null; route = null; seq = 0L
            } else if (state == DroneCommProtocol.MissionState.DATA_COLLECTION) {
                // 同一次飞行临时进入采集，保留起始读数，仍需人工确认返航。
                preflight = false; boundForReturn = false
            } else if (state !in setOf(2,3,5)) {
                preflight = false; boundForReturn = false; startPct = null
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
            boundForReturn = false
        }
        batteryPct = pct
        landPct = landing?.takeIf { it in 1..100 }
        protection = flightProtection
        batteryAt=now
        if (mission == 1 && startPct == null && fresh(missionAt,now) &&
            pct != null && pct > 0) startPct = pct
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
            // A missing route revokes one-click eligibility, not the flight's battery sample.
            if (scope!=null && route!=null) {
                epoch++
                boundForReturn=false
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
            ((flags and 4)!=0 && ((flags and 2)==0 || total==0L))) {
            route=null; return false
        }
        val nextScope=Scope(s[1],run,rev)
        if (scope==nextScope && n<=seq) return false
        if (scope!=null && !fresh(routeAt,now)) {
            preflight=false; boundForReturn=false
        }
        if (scope!=nextScope) {
            val previous=scope
            if (previous!=null && (previous.task!=nextScope.task || previous.run!=nextScope.run)) {
                startPct=null
            }
            boundForReturn=previous==null && preflight && mission in setOf(2,3,5) &&
                fresh(missionAt,now) && fresh(batteryAt,now) && startPct!=null
            preflight=false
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
        val sample=batteryDecision(r, startPct, pct)
        if (protectionLatched) return sample.copy(kind=Kind.PROTECTED)
        val direct=sample.kind==Kind.SUFFICIENT && boundForReturn && mission==5 && fresh(missionAt,now) &&
            r!=null && r.qualified && r.paused && r.progressMm>=1000L &&
            (sample.consumedPct ?: 0)>=2 && landPct!=null && protection==Protection.IDLE
        return sample.copy(canSendImmediately=direct)
    }

    companion object {
        // Shared by real battery readings and display-only samples. No command eligibility here.
        fun batteryDecision(route: Route?, start: Int?, current: Int?): Decision {
            val sample = Decision(Kind.UNKNOWN, route, current, start)
            val needed = sample.neededPct ?: return sample
            return sample.copy(kind = if (current != null && current > needed) Kind.SUFFICIENT else Kind.INSUFFICIENT)
        }

        private val UUID=Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private const val MAX_MM=1_000_000_000L
        private const val FRESH_MS=2500L
        private fun fresh(at: Long, now: Long): Boolean = at>=0 && now>=at && now-at<=FRESH_MS
    }
}
