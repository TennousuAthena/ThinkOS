package moe.kiwi.thinkos.ui

import kotlin.math.abs
import kotlin.math.roundToInt

/** Pure gesture and backdrop invariants shared by [ThinkStage] and [PanelHost]. */
internal object StageGesturePolicy {
    const val RUBBER_BAND_FACTOR = .16f
    private const val SETTLED_EPSILON = .5f

    enum class PanelEndAction { NONE, SETTLE_OPEN, SETTLE_CLOSED, SCHEDULE_IDLE }

    /** Full-screen opaque pages never shift away from viewport edges when there is no neighbor to reveal. */
    fun dragTranslation(displayed: Float, hasNeighbor: Boolean, currentOpaque: Boolean): Float = when {
        hasNeighbor -> displayed.roundToInt().toFloat()
        currentOpaque -> 0f
        else -> displayed * RUBBER_BAND_FACTOR
    }

    /** Release velocity matches the attenuated drag scale when rebounding without a neighbor. */
    fun releaseVelocity(speed: Float, hasNeighbor: Boolean): Float =
        if (hasNeighbor) speed else speed * RUBBER_BAND_FACTOR

    /** Keeps the ambient hardware layer hidden whenever opaque/quiet pages fully cover the viewport. */
    fun ambientCovered(
        currentCoversAmbient: Boolean,
        hasNeighbor: Boolean,
        neighborCoversAmbient: Boolean,
        translationX: Float,
        translationY: Float,
        scaleX: Float,
        scaleY: Float,
        appTransitionRunning: Boolean,
        springsRunning: Boolean,
    ): Boolean {
        if (!currentCoversAmbient || appTransitionRunning || scaleX != 1f || scaleY != 1f) return false
        if (hasNeighbor) return neighborCoversAmbient
        return !springsRunning && abs(translationX) < SETTLED_EPSILON && abs(translationY) < SETTLED_EPSILON
    }

    /** Ensures an interrupted [PanelHost] can never remain stranded partially open after a child consumes a touch. */
    fun panelTouchEndAction(
        showing: Boolean,
        closing: Boolean,
        settling: Boolean,
        progress: Float,
        targetOpen: Boolean,
    ): PanelEndAction {
        if (!showing || closing || settling) return PanelEndAction.NONE
        if (progress < 1f || !targetOpen) {
            return if (progress > .5f) PanelEndAction.SETTLE_OPEN else PanelEndAction.SETTLE_CLOSED
        }
        return PanelEndAction.SCHEDULE_IDLE
    }
}
