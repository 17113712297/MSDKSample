package com.example.msdksample

import com.example.msdksample.ui.ReturnDialogContent
import org.junit.Assert.*
import org.junit.Test

class ReturnDialogContentTest {
    @Test fun insufficientShowsTwoChoicesAndEmphasizesRequirement() {
        val sample = ReturnPreview.INSUFFICIENT.decision()!!
        for (preview in listOf(false, true)) {
            val content = ReturnDialogContent(sample, preview)
            assertEquals(preview, content.title.startsWith("【模拟】"))
            assertTrue(content.confirm)
            assertTrue(content.highlightNeeded)
            assertEquals("12.6 m", ReturnDialogContent(sample.copy(route = sample.route!!.copy(
                progressMm = 12612, returnMm = 12612)), preview).progress)
            assertEquals("60.0 m", content.returnDistance)
            assertEquals("40%", content.consumed)
            assertEquals("50%", content.needed)
        }
    }

    @Test fun confirmedAutomaticAndSimulatedSufficientHaveSingleButton() {
        val sample = ReturnPreview.SUFFICIENT.decision()!!
        assertFalse(ReturnDialogContent(sample, true).confirm)
        assertTrue(ReturnDialogContent(sample, false).confirm)
        val direct = ReturnDialogContent(sample.copy(canSendImmediately = true), false)
        assertFalse(direct.confirm)
        assertFalse(direct.highlightNeeded)
    }

    @Test fun unknownKeepsMissingValuesAndProtectionCannotOfferReturn() {
        val unknown = ReturnDialogContent(ReturnPreview.UNKNOWN.decision()!!.copy(route = null), false)
        assertEquals(listOf("--", "--", "--", "--"),
            listOf(unknown.progress, unknown.consumed, unknown.returnDistance, unknown.needed))
        assertTrue(unknown.confirm)
        assertFalse(unknown.highlightNeeded)
        for (preview in listOf(true, false)) {
            assertFalse(ReturnDialogContent(ReturnPreview.PROTECTED.decision()!!, preview).confirm)
        }
    }
}
