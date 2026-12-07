package moe.kiwi.thinkos.ui

import kotlin.math.max
import kotlin.math.min

/**
 * Where the slots of the control sheet sit (ADR-035). Pure arithmetic, so it is tested without a device.
 *
 * A portrait sheet is one aligned column. A landscape sheet is wide and compact: when no media is active, the 3×2 toggles
 * sit beside the two sliders on the exact same two-row grid; when media is active, toggles and sliders stack on the left
 * beside the media controls on the right so the sheet stays short and balanced.
 */
internal object PanelGeometry {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /** [width] and [height] are the whole sheet; a slot that is not shown has no box. */
    class Plan(val width: Int, val height: Int, val header: Box?, val quick: Box?, val levels: Box?, val media: Box?, val footer: Box?, val update: Box? = null)

    private const val SHEET_MAX_DP = 720f
    private const val PAD_X_DP = 20f
    private const val PAD_TOP_DP = 14f
    internal const val PAD_BOTTOM_DP = 22f
    private const val GAP_DP = 10f
    private const val HEADER_GAP_DP = 12f
    private const val COL_GAP_DP = 14f
    private const val HEADER_DP = 48f
    private const val QUICK_ROW_DP = 68f
    private const val QUICK_COMPACT_ROW_DP = 64f
    private const val QUICK_COMPACT_GAP_DP = 8f
    private const val LEVEL_DP = 58f
    private const val LEVEL_COMPACT_DP = 56f
    private const val MEDIA_DP = 148f
    private const val FOOTER_DP = 48f
    private const val UPDATE_DP = 52f

    /** Four legacy toggles keep their row; six readable controls use three columns. */
    fun quickColumns(count: Int): Int = if (count > 4) 3 else count.coerceAtLeast(1)
    fun quickRows(count: Int): Int = (count.coerceAtLeast(1) + quickColumns(count) - 1) / quickColumns(count)

    /** Uniform gutter shared by quick tiles and level sliders inside their boxes. */
    fun gridGapPx(density: Float, compact: Boolean): Int =
        ((if (compact) QUICK_COMPACT_GAP_DP else GAP_DP) * density).toInt()

    fun plan(screenWidth: Int, screenHeight: Int, density: Float, header: Boolean, quick: Boolean, levels: Int, media: Boolean, footer: Boolean,
             footerTextWidth: Int? = null, update: Boolean = false, quickCount: Int = 4): Plan {
        fun px(dp: Float) = (dp * density).toInt()
        val landscape = screenWidth > screenHeight
        val width = if (landscape) min(screenWidth, px(SHEET_MAX_DP)) else screenWidth
        val padX = px(PAD_X_DP)
        val gap = px(GAP_DP)
        val headerGap = px(HEADER_GAP_DP)
        val colGap = px(COL_GAP_DP)
        val inner = (width - 2 * padX).coerceAtLeast(0)
        var y = px(PAD_TOP_DP)
        var lastGap = 0
        fun next(height: Int, spacing: Int = gap) { y += height + spacing; lastGap = spacing }

        var headerBox: Box? = null
        var footerBox: Box? = null
        // Landscape is short: the time and the network action share the top row instead of taking a row each.
        val sharedRow = landscape && header && footer
        if (sharedRow) {
            // A localized date needs most of the row. Reserve the network
            // caption's natural width instead of splitting it into equal halves.
            val footerWidth = (footerTextWidth ?: ((inner - gap) / 4)).coerceIn(0, (inner - gap).coerceAtLeast(0) / 3)
            val headerWidth = (inner - gap - footerWidth).coerceAtLeast(0)
            headerBox = Box(padX, y, padX + headerWidth, y + px(HEADER_DP))
            footerBox = Box(padX + headerWidth + gap, y, padX + inner, y + px(HEADER_DP))
            next(px(HEADER_DP), headerGap)
        } else if (header) { headerBox = Box(padX, y, padX + inner, y + px(HEADER_DP)); next(px(HEADER_DP), headerGap) }

        val rows = quickRows(quickCount)
        val sideBySideLevels = landscape && !media && quick && levels > 0 && rows >= 2
        val twoColumnsMedia = landscape && (media || (update && rows < 2)) && (quick || levels > 0)
        val compactTwoCol = twoColumnsMedia && media && quick && levels > 0 && rows >= 2
        val tileGap = if (compactTwoCol) px(QUICK_COMPACT_GAP_DP) else gap
        val quickRowPx = if (compactTwoCol) px(QUICK_COMPACT_ROW_DP) else px(QUICK_ROW_DP)
        val quickHeight = rows * quickRowPx + (rows - 1) * tileGap
        val levelUnit = if (compactTwoCol) px(LEVEL_COMPACT_DP) else px(LEVEL_DP)
        val levelHeight = levels * levelUnit
        val mediaHeight = if (media) px(MEDIA_DP) else 0

        var quickBox: Box? = null
        var levelsBox: Box? = null
        var mediaBox: Box? = null
        var updateBox: Box? = null
        if (twoColumnsMedia) {
            val left = if (rows >= 2) (inner - colGap) * 56 / 100 else (inner - colGap) / 2
            val rightLeft = padX + left + colGap
            var ly = y
            if (quick) { quickBox = Box(padX, ly, padX + left, ly + quickHeight); ly += quickHeight + gap }
            if (levels > 0) { levelsBox = Box(padX, ly, padX + left, ly + levelHeight); ly += levelHeight }
            val leftHeight = (if (quick) quickHeight else 0) + (if (quick && levels > 0) gap else 0) + levelHeight
            val updateH = if (update) px(UPDATE_DP) else 0
            val rightMin = mediaHeight + (if (media && update) gap else 0) + updateH
            val rowHeight = max(leftHeight, rightMin)
            if (media) {
                val mediaBottom = if (update) y + rowHeight - gap - updateH else y + rowHeight
                mediaBox = Box(rightLeft, y, padX + inner, mediaBottom)
            }
            if (update) {
                val updateY = if (media) y + rowHeight - updateH else y
                updateBox = Box(rightLeft, updateY, padX + inner, updateY + updateH)
            }
            next(rowHeight)
        } else if (sideBySideLevels) {
            val left = (inner - colGap) * 60 / 100
            val matchedLevels = max(quickHeight, levelHeight)
            quickBox = Box(padX, y, padX + left, y + quickHeight)
            levelsBox = Box(padX + left + colGap, y, padX + inner, y + matchedLevels)
            next(max(quickHeight, matchedLevels))
        } else {
            if (quick) { quickBox = Box(padX, y, padX + inner, y + quickHeight); next(quickHeight) }
            if (levels > 0) { levelsBox = Box(padX, y, padX + inner, y + levelHeight); next(levelHeight) }
            if (media) { mediaBox = Box(padX, y, padX + inner, y + mediaHeight); next(mediaHeight) }
        }
        if (update && !twoColumnsMedia) {
            // Portrait shares the footer row rather than covering more of the
            // clock. The result opens full notes; the network link stays present.
            val reserved = if (footer && !sharedRow) (footerTextWidth ?: inner / 4).coerceIn(0, (inner - gap).coerceAtLeast(0) / 3) else 0
            val right = if (reserved > 0) padX + inner - reserved - gap else padX + inner
            updateBox = Box(padX, y, right, y + px(UPDATE_DP))
            if (footer && !sharedRow) footerBox = Box(padX + inner - reserved, y, padX + inner, y + px(UPDATE_DP))
            next(px(UPDATE_DP))
        } else if (footer && !sharedRow) {
            footerBox = Box(padX, y, padX + inner, y + px(FOOTER_DP))
            next(px(FOOTER_DP))
        }
        // The last block has no gap after it; the bottom padding follows its edge.
        val bottom = y - lastGap
        return Plan(width, bottom + px(PAD_BOTTOM_DP), headerBox, quickBox, levelsBox, mediaBox, footerBox, updateBox)
    }

    /** How far down a finger must pull, as a fraction of the sheet, for the sheet to open when it is let go. */
    const val OPEN_FRACTION = .22f
    /** A flick faster than this opens (or closes) the sheet whatever the distance, in dp per second. */
    const val FLICK_DP_PER_SECOND = 700f

    /** What happens on release: open, or fall back closed. [progress] is 0 (closed) to 1 (open). */
    fun settlesOpen(progress: Float, velocityPxPerSecond: Float, density: Float, wasOpen: Boolean): Boolean {
        val flick = FLICK_DP_PER_SECOND * density
        if (velocityPxPerSecond > flick) return true
        if (velocityPxPerSecond < -flick) return false
        // The same share of the sheet decides both ways: a closed sheet opens after that much pull down, an open one closes after that much pull up.
        return if (wasOpen) progress > 1f - OPEN_FRACTION else progress > OPEN_FRACTION
    }
}
