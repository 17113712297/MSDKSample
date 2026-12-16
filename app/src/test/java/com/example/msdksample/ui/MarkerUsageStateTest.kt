package com.example.msdksample.ui

import org.junit.Assert.*
import org.junit.Test

class MarkerUsageStateTest {

    @Test fun endIsUnavailableUntilStartIsMarked() {
        val state = MarkerUsageState()
        assertTrue(state.startAllowed)
        assertFalse(state.endAllowed)
        assertFalse(state.markEnd())
        assertFalse(state.endUsed)
    }

    @Test fun startBecomesUsedAndOnlyEndRemainsAvailable() {
        val state = MarkerUsageState()
        assertTrue(state.markStart())
        assertTrue(state.startUsed)
        assertFalse(state.startAllowed)
        assertTrue(state.endAllowed)
    }

    @Test fun eachMarkerCanOnlyBeMarkedOncePerRound() {
        val state = MarkerUsageState()
        assertTrue(state.markStart())
        assertFalse(state.markStart())
        assertTrue(state.markEnd())
        assertFalse(state.markEnd())
        assertFalse(state.startAllowed)
        assertFalse(state.endAllowed)
    }

    @Test fun resetReopensBothMarkersForNextRound() {
        val state = MarkerUsageState()
        state.markStart()
        state.markEnd()
        state.reset()
        assertTrue(state.startAllowed)
        assertFalse(state.endUsed)
        assertFalse(state.endAllowed)
    }
}
