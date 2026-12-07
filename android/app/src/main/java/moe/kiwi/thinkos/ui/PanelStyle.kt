package moe.kiwi.thinkos.ui

/**
 * Palette-derived colours for the control sheet (ADR-035, ADR-044).
 *
 * Pure sRGB arithmetic with no Android dependency so contrast and theme-transition invariants are verified on the JVM.
 * In light themes the sheet uses a cool mist backdrop so crisp white tiles and sliders stay clearly separated from white
 * cards below without borders, shadows or translucency; in dark themes the sheet keeps `surface` with `divider` controls.
 */
internal object PanelStyle {
    private const val WHITE = 0xffffffff.toInt()
    const val TILE_RADIUS_DP = 16f

    internal fun mix(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val aa = a ushr 24 and 255
        val ar = a ushr 16 and 255
        val ag = a ushr 8 and 255
        val ab = a and 255
        val ba = b ushr 24 and 255
        val br = b ushr 16 and 255
        val bg = b ushr 8 and 255
        val bb = b and 255
        return ((aa + ((ba - aa) * k).toInt()) shl 24) or
            ((ar + ((br - ar) * k).toInt()) shl 16) or
            ((ag + ((bg - ag) * k).toInt()) shl 8) or
            (ab + ((bb - ab) * k).toInt())
    }

    /** Continuous 0 (dark) .. 1 (light) factor so the 2-second LIGHT <-> DARK transition never snaps. */
    private fun lightFactor(palette: Palette): Float {
        val r = palette.surface ushr 16 and 255
        val g = palette.surface ushr 8 and 255
        val b = palette.surface and 255
        val luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
        return ((luma - 0.11f) / (1f - 0.11f)).coerceIn(0f, 1f)
    }

    fun sheetBackground(palette: Palette): Int =
        mix(palette.surface, mix(palette.bg, palette.divider, 0.45f), lightFactor(palette))

    fun controlSurface(palette: Palette): Int =
        mix(palette.divider, palette.surface, lightFactor(palette))

    fun pressedControlSurface(palette: Palette): Int =
        mix(mix(palette.divider, palette.secondary, 0.18f), mix(palette.surface, palette.divider, 0.72f), lightFactor(palette))

    fun activeFill(palette: Palette): Int = palette.accentText

    fun activeForeground(palette: Palette): Int {
        val fill = activeFill(palette)
        return if (TileColor.contrast(fill, WHITE) >= TileColor.contrast(fill, palette.bg)) WHITE else palette.bg
    }

    fun offLabel(palette: Palette): Int = mix(palette.primary, palette.secondary, 0.25f)

    fun sliderRail(palette: Palette): Int =
        mix(mix(palette.divider, palette.secondary, 0.28f), palette.divider, lightFactor(palette))

    fun handleColor(palette: Palette): Int =
        mix(mix(palette.divider, palette.secondary, 0.30f), mix(palette.divider, palette.secondary, 0.35f), lightFactor(palette))
}
