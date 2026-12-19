package moe.kiwi.thinkos.ui

/**
 * The header of the control sheet when it holds two texts: the first stands at the start edge (the time) and the second at the
 * end edge (the date), whichever way the language runs. Pure arithmetic, so it is tested without a device.
 */
internal object PanelHeaderRow {
    /** Left and right edge of one text, in pixels from the left edge of the row. */
    data class Span(val left: Int, val right: Int) {
        val width: Int get() = right - left
    }

    class Plan(val lead: Span, val trail: Span)

    /**
     * [leadWidth] and [trailWidth] are what the two texts would take on one line. The first keeps what it needs (up to the whole
     * row); the second gets the room that is left, less [gap], and is cut with an ellipsis if it needs more. The two never overlap.
     * Left to right the first text is at the left edge and the second at the right edge; right to left they trade places.
     */
    fun plan(width: Int, leadWidth: Int, trailWidth: Int, gap: Int, rtl: Boolean): Plan {
        val row = width.coerceAtLeast(0)
        val lead = leadWidth.coerceIn(0, row)
        val trail = trailWidth.coerceIn(0, (row - lead - gap.coerceAtLeast(0)).coerceAtLeast(0))
        return if (rtl) Plan(Span(row - lead, row), Span(0, trail)) else Plan(Span(0, lead), Span(row - trail, row))
    }
}
