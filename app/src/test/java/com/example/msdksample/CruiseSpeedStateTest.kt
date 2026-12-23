package com.example.msdksample

import org.junit.Assert.*
import org.junit.Test

class CruiseSpeedStateTest {
    @Test fun readAndSingleSaveKeepOtherDrafts() {
        val s = CruiseSpeedState()
        val read = s.read()!!
        assertTrue(s.receive("cruise_speeds=" + read.substringBefore('|') + "|ok|0.5|0.2|10"))
        s.move(0, 7); s.move(1, 0)
        val write = s.save(1)!!
        assertEquals("set|z_speed_mps|0.05", write.substringAfter('|'))
        assertNull(s.save(0))
        assertFalse(s.receive("cruise_speeds=" + read.substringBefore('|') + "|ok|0.5|0.2|10"))
        assertTrue(s.receive("cruise_speeds=" + write.substringBefore('|') + "|ok|0.5|0.05|10"))
        assertEquals(7, s.drafts[0])
        assertEquals(4, s.saved!![0])
        assertEquals(0, s.saved!![1])
    }

    @Test fun malformedOffGridAndMissingConfirmationNeverSucceed() {
        val s = CruiseSpeedState()
        val id = s.read()!!.substringBefore('|')
        s.receive("cruise_speeds=" + id + "|ok|0.5|0.24|10")
        assertNull(s.saved); assertFalse(s.busy); assertNull(s.save(1))
        val old = s.read()!!.substringBefore('|')
        s.timeout()
        assertFalse(s.receive("cruise_speeds=" + old + "|ok|0.5|0.2|10"))
        assertNull(s.saved); assertNull(s.save(1))
    }

    @Test fun endpointsUseExactSteps() {
        assertEquals(listOf("0.1","0.05","2"), CruiseSpeedState.fields.map { it.value(0) })
        assertEquals(listOf("2","1","40"), CruiseSpeedState.fields.map { it.value(it.last) })
        assertNull(CruiseSpeedState.fields[2].index("3"))
    }
}
