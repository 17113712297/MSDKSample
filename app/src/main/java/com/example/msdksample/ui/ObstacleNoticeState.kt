package com.example.msdksample.ui

/** Pure state reducer. A missing heartbeat is unknown; it never means obstacle clear. */
class ObstacleNoticeState {
    var visible: Int? = null
        private set
    var event: Long = 0
        private set
    private var session = 0L
    private var seq = 0L
    private var ownerSession = 0L
    data class AlertKey(val session: Long, val event: Long, val code: Int)
    val alertKey: AlertKey? get() = visible?.let { AlertKey(ownerSession, event, it) }
    private var seenAt = 0L
    private var maxEvent = 0L
    fun accept(bytes: ByteArray, now: Long): Boolean {
        if (bytes.size !in 9..90) return false
        val s = String(bytes, Charsets.US_ASCII).split('|')
        if (s.size != 5 || s[0] != "1" || s.drop(1).any { it.isEmpty() || it.length>19 || !it.all { c -> c in '0'..'9' } }) return false
        val source=s[1].toLongOrNull() ?: return false
        val n=s[2].toLongOrNull() ?: return false
        val id=s[3].toLongOrNull() ?: return false
        val code=s[4].toIntOrNull() ?: return false
        if(source<=0 || n<=0 || source<session || code !in 0..4 || (id==0L && code!=0)) return false
        if(source!=session) {
            if(visible!=null) visible=0
            session=source; seq=0; maxEvent=0
        }
        if(n<=seq || id<maxEvent) return false
        seq=n; maxEvent=id; seenAt=now
        when(code) {
            0 -> if(visible!=null) visible=0
            1,2,3 -> { ownerSession=source; event=id; visible=code }
            4 -> if(ownerSession==source && event==id) visible=null
        }
        return true
    }
    fun unknown() { if(visible!=null) visible=0 }
    fun expire(now: Long) {
        if(visible!=null && (now<seenAt || now-seenAt>=3500)) visible=0
    }
}
