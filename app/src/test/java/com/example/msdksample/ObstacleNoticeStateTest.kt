package com.example.msdksample
import com.example.msdksample.ui.ObstacleNoticeState
import org.junit.Assert.*
import org.junit.Test

class ObstacleNoticeStateTest {
    private fun packet(session: Long, seq: Long, event: Long, state: Int) =
        "1|$session|$seq|$event|$state".toByteArray(Charsets.US_ASCII)
    @Test fun oneEpisodeUntilExplicitClear() {
        val s=ObstacleNoticeState()
        assertFalse(s.accept("not a status".toByteArray(),0)); assertNull(s.visible)
        s.accept(packet(10,1,3,1),10); assertEquals(1,s.visible)
        s.accept(packet(10,2,3,1),20); assertEquals(3L,s.event)
        assertFalse(s.accept(packet(10,1,3,4),30)); assertEquals(1,s.visible)
        s.accept(packet(10,3,3,3),40); assertEquals(3,s.visible)
        s.expire(5000); assertEquals(0,s.visible)
        s.accept(packet(10,4,3,3),5010); assertEquals(3,s.visible)
        s.accept(packet(10,5,3,4),5020); assertNull(s.visible)
    }
    @Test fun unrelatedOrNewSessionDoesNotClearOldAlert() {
        val s=ObstacleNoticeState(); s.accept(packet(10,1,4,2),5)
        s.accept(packet(11,1,0,0),10); assertEquals(0,s.visible)
        s.accept(packet(11,2,1,4),20); assertEquals(0,s.visible)
        assertFalse(s.accept(packet(10,2,4,4),30))
        s.accept(packet(11,3,2,2),40); assertEquals(2,s.visible)
        s.accept(packet(11,4,2,4),50); assertNull(s.visible)
        s.accept(packet(11,5,2,0),60); assertNull(s.visible)
    }
    @Test fun audioChangesOnlyForNewEpisodeOrState() {
        val s = ObstacleNoticeState()
        s.accept(packet(10,1,3,1),10)
        val first = s.alertKey
        assertNotNull(first)
        s.accept(packet(10,2,3,1),20)
        assertEquals(first, s.alertKey)
        s.accept(packet(10,3,3,2),30)
        assertNotEquals(first, s.alertKey)
        val paused = s.alertKey
        s.accept(packet(10,4,4,2),40)
        assertNotEquals(paused, s.alertKey)
        val next = s.alertKey
        s.accept(packet(11,1,4,2),50)
        assertNotEquals(next, s.alertKey)
        s.expire(3550)
        val unknown = s.alertKey
        assertNotNull(unknown)
        assertNotEquals(next, unknown)
        s.expire(5000)
        assertEquals(unknown, s.alertKey)
        s.accept(packet(11,2,4,4),5010)
        assertNull(s.alertKey)
    }
}
