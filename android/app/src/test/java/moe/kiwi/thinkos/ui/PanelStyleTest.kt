package moe.kiwi.thinkos.ui

import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PanelStyleTest {
    private fun blend(a: Palette, b: Palette, t: Float) = Palette(
        PanelStyle.mix(a.bg, b.bg, t),
        PanelStyle.mix(a.surface, b.surface, t),
        PanelStyle.mix(a.primary, b.primary, t),
        PanelStyle.mix(a.secondary, b.secondary, t),
        PanelStyle.mix(a.accent, b.accent, t),
        PanelStyle.mix(a.accentText, b.accentText, t),
        PanelStyle.mix(a.divider, b.divider, t),
        PanelStyle.mix(a.warn, b.warn, t),
        PanelStyle.mix(a.warnText, b.warnText, t),
    )

    @Test fun textAndControlsMeetContrastRequirementsInBothThemes() {
        for (palette in listOf(Palette.LIGHT, Palette.DARK)) {
            val sheet = PanelStyle.sheetBackground(palette)
            val control = PanelStyle.controlSurface(palette)
            val activeFill = PanelStyle.activeFill(palette)
            val activeFg = PanelStyle.activeForeground(palette)
            val offLabel = PanelStyle.offLabel(palette)

            assertNotEquals("control tile separates from sheet", sheet, control)
            assertTrue("header primary on sheet >= 4.5", TileColor.contrast(palette.primary, sheet) >= 4.5)
            assertTrue("update text on sheet >= 4.5", TileColor.contrast(offLabel, sheet) >= 4.5)
            assertTrue("off icon on control >= 4.5", TileColor.contrast(palette.primary, control) >= 4.5)
            assertTrue("off label on control >= 4.5", TileColor.contrast(offLabel, control) >= 4.5)
            assertTrue("active text/icon on active tile >= 4.5", TileColor.contrast(activeFg, activeFill) >= 4.5)
            assertTrue("active slider fill on control >= 3.0", TileColor.contrast(activeFill, control) >= 3.0)
        }
    }

    @Test fun lightSheetSeparatesFromPureWhiteCardsWithoutBorderOrScrim() {
        val sheet = PanelStyle.sheetBackground(Palette.LIGHT)
        val control = PanelStyle.controlSurface(Palette.LIGHT)
        assertNotEquals(0xffffffff.toInt(), sheet)
        assertTrue(TileColor.luminance(control) > TileColor.luminance(sheet))
        assertTrue(TileColor.luminance(PanelStyle.controlSurface(Palette.DARK)) > TileColor.luminance(PanelStyle.sheetBackground(Palette.DARK)))
    }

    @Test fun lightDarkTransitionInterpolatesContinuouslyWithoutSnapping() {
        var prevSheet = PanelStyle.sheetBackground(Palette.DARK)
        var prevControl = PanelStyle.controlSurface(Palette.DARK)
        for (step in 1..20) {
            val p = blend(Palette.DARK, Palette.LIGHT, step / 20f)
            val nextSheet = PanelStyle.sheetBackground(p)
            val nextControl = PanelStyle.controlSurface(p)
            val sheetJump = abs(TileColor.luminance(nextSheet) - TileColor.luminance(prevSheet))
            val controlJump = abs(TileColor.luminance(nextControl) - TileColor.luminance(prevControl))
            assertTrue("sheet luminance jump $sheetJump too large at step $step", sheetJump < 0.15)
            assertTrue("control luminance jump $controlJump too large at step $step", controlJump < 0.15)
            prevSheet = nextSheet
            prevControl = nextControl
        }
    }
}
