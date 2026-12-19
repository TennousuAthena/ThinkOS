package moe.kiwi.thinkos.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelHeaderRowTest {
    @Test fun theFirstTextStandsAtTheStartAndTheSecondAtTheEnd() {
        val plan = PanelHeaderRow.plan(width = 760, leadWidth = 130, trailWidth = 390, gap = 20, rtl = false)
        assertEquals(PanelHeaderRow.Span(0, 130), plan.lead)
        assertEquals(PanelHeaderRow.Span(370, 760), plan.trail)
    }

    @Test fun rightToLeftTradesPlacesSoTheTimeStaysAtTheStartOfTheLine() {
        val plan = PanelHeaderRow.plan(width = 760, leadWidth = 130, trailWidth = 390, gap = 20, rtl = true)
        assertEquals(PanelHeaderRow.Span(630, 760), plan.lead)
        assertEquals(PanelHeaderRow.Span(0, 390), plan.trail)
    }

    @Test fun aDateThatDoesNotFitIsCutAndNeverCoversTheTime() {
        for (rtl in listOf(false, true)) {
            val plan = PanelHeaderRow.plan(width = 400, leadWidth = 130, trailWidth = 390, gap = 20, rtl = rtl)
            assertEquals(130, plan.lead.width)
            assertEquals(400 - 130 - 20, plan.trail.width)
            val first = if (rtl) plan.trail else plan.lead
            val second = if (rtl) plan.lead else plan.trail
            assertTrue("the texts overlap: $first $second", first.right + 20 <= second.left)
        }
    }

    @Test fun aRowTooNarrowForBothKeepsTheTimeAndDropsTheDate() {
        val plan = PanelHeaderRow.plan(width = 100, leadWidth = 130, trailWidth = 390, gap = 20, rtl = false)
        assertEquals(PanelHeaderRow.Span(0, 100), plan.lead)
        assertEquals(0, plan.trail.width)
    }

    @Test fun anEmptyOrNegativeRowIsSafe() {
        for (rtl in listOf(false, true)) {
            for (width in listOf(0, -5)) {
                val plan = PanelHeaderRow.plan(width, 130, 390, 20, rtl)
                assertEquals(0, plan.lead.width)
                assertEquals(0, plan.trail.width)
            }
        }
        // a text with nothing to say takes no room, and the other keeps its edge
        val plan = PanelHeaderRow.plan(760, 0, 390, 20, false)
        assertEquals(0, plan.lead.width)
        assertEquals(PanelHeaderRow.Span(370, 760), plan.trail)
        assertEquals(PanelHeaderRow.Span(0, 130), PanelHeaderRow.plan(760, 130, 0, 20, false).lead)
    }
}
