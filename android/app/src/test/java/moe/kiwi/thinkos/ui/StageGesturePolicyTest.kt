package moe.kiwi.thinkos.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StageGesturePolicyTest {
    @Test fun opaquePageWithoutNeighborStaysPinnedToViewportEdges() {
        assertEquals(0f, StageGesturePolicy.dragTranslation(640f, hasNeighbor = false, currentOpaque = true), 0f)
        assertEquals(0f, StageGesturePolicy.dragTranslation(-420f, hasNeighbor = false, currentOpaque = true), 0f)
    }

    @Test fun nonOpaquePageWithoutNeighborKeepsRubberBandGive() {
        assertEquals(16f, StageGesturePolicy.dragTranslation(100f, hasNeighbor = false, currentOpaque = false), 0.001f)
        assertEquals(-32f, StageGesturePolicy.dragTranslation(-200f, hasNeighbor = false, currentOpaque = false), 0.001f)
    }

    @Test fun dragWithNeighborSnapsToIntegerPixelsRegardlessOfOpacity() {
        assertEquals(123f, StageGesturePolicy.dragTranslation(123.4f, hasNeighbor = true, currentOpaque = true), 0f)
        assertEquals(-88f, StageGesturePolicy.dragTranslation(-87.6f, hasNeighbor = true, currentOpaque = false), 0f)
    }

    @Test fun releaseVelocityScalesOnlyWhenReboundingWithoutNeighbor() {
        assertEquals(1500f, StageGesturePolicy.releaseVelocity(1500f, hasNeighbor = true), 0f)
        assertEquals(240f, StageGesturePolicy.releaseVelocity(1500f, hasNeighbor = false), 0.001f)
        assertEquals(-160f, StageGesturePolicy.releaseVelocity(-1000f, hasNeighbor = false), 0.001f)
    }

    @Test fun ambientStaysCoveredDuringOpaqueVerticalPullAndOpaqueSwipe() {
        assertTrue(
            StageGesturePolicy.ambientCovered(
                currentCoversAmbient = true,
                hasNeighbor = false,
                neighborCoversAmbient = false,
                translationX = 0f,
                translationY = 0f,
                scaleX = 1f,
                scaleY = 1f,
                appTransitionRunning = false,
                springsRunning = false,
            ),
        )
        assertTrue(
            StageGesturePolicy.ambientCovered(
                currentCoversAmbient = true,
                hasNeighbor = true,
                neighborCoversAmbient = true,
                translationX = -240f,
                translationY = 0f,
                scaleX = 1f,
                scaleY = 1f,
                appTransitionRunning = false,
                springsRunning = true,
            ),
        )
    }

    @Test fun ambientUncoversForTranslucentNeighborReboundPressFeedbackOrAppTransition() {
        assertFalse(
            StageGesturePolicy.ambientCovered(
                currentCoversAmbient = true,
                hasNeighbor = true,
                neighborCoversAmbient = false,
                translationX = -100f,
                translationY = 0f,
                scaleX = 1f,
                scaleY = 1f,
                appTransitionRunning = false,
                springsRunning = false,
            ),
        )
        assertFalse(
            StageGesturePolicy.ambientCovered(
                currentCoversAmbient = true,
                hasNeighbor = false,
                neighborCoversAmbient = false,
                translationX = 0f,
                translationY = 24f,
                scaleX = 1f,
                scaleY = 1f,
                appTransitionRunning = false,
                springsRunning = false,
            ),
        )
        assertFalse(
            StageGesturePolicy.ambientCovered(
                currentCoversAmbient = true,
                hasNeighbor = false,
                neighborCoversAmbient = false,
                translationX = 0f,
                translationY = 0f,
                scaleX = 0.985f,
                scaleY = 0.985f,
                appTransitionRunning = false,
                springsRunning = false,
            ),
        )
        assertFalse(
            StageGesturePolicy.ambientCovered(
                currentCoversAmbient = true,
                hasNeighbor = false,
                neighborCoversAmbient = false,
                translationX = 0f,
                translationY = 0f,
                scaleX = 1f,
                scaleY = 1f,
                appTransitionRunning = true,
                springsRunning = false,
            ),
        )
        assertFalse(
            StageGesturePolicy.ambientCovered(
                currentCoversAmbient = true,
                hasNeighbor = false,
                neighborCoversAmbient = false,
                translationX = 0f,
                translationY = 0f,
                scaleX = 1f,
                scaleY = 1f,
                appTransitionRunning = false,
                springsRunning = true,
            ),
        )
        assertFalse(
            StageGesturePolicy.ambientCovered(
                currentCoversAmbient = false,
                hasNeighbor = false,
                neighborCoversAmbient = false,
                translationX = 0f,
                translationY = 0f,
                scaleX = 1f,
                scaleY = 1f,
                appTransitionRunning = false,
                springsRunning = false,
            ),
        )
    }

    @Test fun panelTouchEndActionRecoversInterruptedSettleAndKeepsOpenIdle() {
        assertEquals(
            StageGesturePolicy.PanelEndAction.SETTLE_CLOSED,
            StageGesturePolicy.panelTouchEndAction(
                showing = true,
                closing = false,
                settling = false,
                progress = 0.25f,
                targetOpen = false,
            ),
        )
        assertEquals(
            StageGesturePolicy.PanelEndAction.SETTLE_OPEN,
            StageGesturePolicy.panelTouchEndAction(
                showing = true,
                closing = false,
                settling = false,
                progress = 0.72f,
                targetOpen = true,
            ),
        )
        assertEquals(
            StageGesturePolicy.PanelEndAction.SETTLE_OPEN,
            StageGesturePolicy.panelTouchEndAction(
                showing = true,
                closing = false,
                settling = false,
                progress = 1f,
                targetOpen = false,
            ),
        )
        assertEquals(
            StageGesturePolicy.PanelEndAction.SCHEDULE_IDLE,
            StageGesturePolicy.panelTouchEndAction(
                showing = true,
                closing = false,
                settling = false,
                progress = 1f,
                targetOpen = true,
            ),
        )
        assertEquals(
            StageGesturePolicy.PanelEndAction.NONE,
            StageGesturePolicy.panelTouchEndAction(
                showing = false,
                closing = false,
                settling = false,
                progress = 0f,
                targetOpen = false,
            ),
        )
        assertEquals(
            StageGesturePolicy.PanelEndAction.NONE,
            StageGesturePolicy.panelTouchEndAction(
                showing = true,
                closing = true,
                settling = false,
                progress = 0.4f,
                targetOpen = false,
            ),
        )
        assertEquals(
            StageGesturePolicy.PanelEndAction.NONE,
            StageGesturePolicy.panelTouchEndAction(
                showing = true,
                closing = false,
                settling = true,
                progress = 0.3f,
                targetOpen = false,
            ),
        )
    }
}
