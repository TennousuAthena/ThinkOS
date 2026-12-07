package moe.kiwi.thinkos.ui

import kotlin.math.pow

/** Opaque sRGB only. No Android dependency: validation and contrast are tested on the JVM. */
object TileColor {
    private val pattern = Regex("#[0-9A-Fa-f]{6}")
    private const val TINT_G = 59.0 / 255.0
    private const val TINT_B = 47.0 / 255.0

    /** Precomputed sRGB-to-linear transfer LUT: eliminates all Math.pow(2.4) calls on the UI thread. */
    private val SRGB_LUT = DoubleArray(256) { i ->
        val c = i / 255.0
        if (c <= .04045) c / 12.92 else ((c + .055) / 1.055).pow(2.4)
    }

    fun parse(value: String?): Int? = value?.takeIf { pattern.matches(it) }
        ?.substring(1)?.toInt(16)?.or(0xff000000.toInt())

    fun resolve(page: String?, card: String?, accent: Int): Int = parse(page) ?: parse(card) ?: accent

    fun luminance(color: Int): Double =
        .2126 * SRGB_LUT[color ushr 16 and 255] +
            .7152 * SRGB_LUT[color ushr 8 and 255] +
            .0722 * SRGB_LUT[color and 255]

    private fun contrastLum(x: Double, y: Double): Double =
        if (x >= y) (x + .05) / (y + .05) else (y + .05) / (x + .05)

    fun contrast(a: Int, b: Int): Double = contrastLum(luminance(a), luminance(b))

    /**
     * Metro tiles are white-on-colour. Black is only for light fills where white cannot reach this contrast.
     * Below the threshold black always passes: contrast(white) * contrast(black) is 21, so black exceeds 4.6.
     */
    const val WHITE_MIN = 4.55
    fun foreground(background: Int): Int = if (contrast(background, -1) >= WHITE_MIN) -1 else 0xff000000.toInt()

    /** Same matrix as ThinkStage. Black/white are chosen after composition in night mode. */
    fun filtered(color: Int, night: Float): Int {
        val n = night.coerceIn(0f, 1f).toDouble()
        val inv = 1.0 - n
        val r = color ushr 16 and 255
        val g = color ushr 8 and 255
        val b = color and 255
        val gray = .2126 * r + .7152 * g + .0722 * b
        val fr = (r * inv + gray * n).toInt().coerceIn(0, 255)
        val fg = (g * inv + gray * TINT_G * n).toInt().coerceIn(0, 255)
        val fb = (b * inv + gray * TINT_B * n).toInt().coerceIn(0, 255)
        return 0xff000000.toInt() or (fr shl 16) or (fg shl 8) or fb
    }

    fun nightForeground(color: Int, night: Float): Int {
        if (night <= 0) return foreground(color)
        return if (contrast(filtered(color, night), filtered(-1, night)) >= WHITE_MIN) -1 else 0xff000000.toInt()
    }

    /** The red matrix compresses contrast. Adjust only when neither composed foreground is readable. */
    fun nightSafe(color: Int, night: Float): Int {
        if (night <= 0f) return color
        val n = night.coerceIn(0f, 1f).toDouble()
        val inv = 1.0 - n
        val gn = TINT_G * n
        val bn = TINT_B * n
        val whiteLum = luminance(filtered(-1, night))
        val blackLum = luminance(filtered(0xff000000.toInt(), night))
        // Precompute the exact luminance thresholds where contrast with white or black reaches WHITE_MIN:
        //   (whiteLum + 0.05) / (lum + 0.05) >= WHITE_MIN  <=>  lum <= (whiteLum + 0.05) / WHITE_MIN - 0.05
        //   (lum + 0.05) / (blackLum + 0.05) >= WHITE_MIN  <=>  lum >= WHITE_MIN * (blackLum + 0.05) - 0.05
        val maxDarkLum = (whiteLum + .05) / WHITE_MIN - .05
        val minLightLum = WHITE_MIN * (blackLum + .05) - .05

        fun readableRgb(r: Int, g: Int, b: Int): Boolean {
            val gray = .2126 * r + .7152 * g + .0722 * b
            val fr = (r * inv + gray * n).toInt().coerceIn(0, 255)
            val fg = (g * inv + gray * gn).toInt().coerceIn(0, 255)
            val fb = (b * inv + gray * bn).toInt().coerceIn(0, 255)
            val lum = .2126 * SRGB_LUT[fr] + .7152 * SRGB_LUT[fg] + .0722 * SRGB_LUT[fb]
            return lum <= maxDarkLum || lum >= minLightLum
        }

        val r0 = color ushr 16 and 255
        val g0 = color ushr 8 and 255
        val b0 = color and 255
        if (readableRgb(r0, g0, b0)) return color

        var lowB = 0.0
        var highB = 1.0
        repeat(16) {
            val t = (lowB + highB) * 0.5
            val k = 1.0 - t
            if (readableRgb((r0 * k).toInt(), (g0 * k).toInt(), (b0 * k).toInt())) highB = t else lowB = t
        }
        // Branch-and-bound: only search toward white up to highB; if not readable at highB, black wins.
        var lowW = 0.0
        var highW = highB
        val kwMax = 1.0 - highW
        val addMax = 255.0 * highW
        if (!readableRgb((r0 * kwMax + addMax).toInt(), (g0 * kwMax + addMax).toInt(), (b0 * kwMax + addMax).toInt())) {
            val k = 1.0 - highB
            return 0xff000000.toInt() or ((r0 * k).toInt() shl 16) or ((g0 * k).toInt() shl 8) or (b0 * k).toInt()
        }
        repeat(16) {
            val t = (lowW + highW) * 0.5
            val k = 1.0 - t
            val add = 255.0 * t
            if (readableRgb((r0 * k + add).toInt(), (g0 * k + add).toInt(), (b0 * k + add).toInt())) highW = t else lowW = t
        }
        return if (highB <= highW) {
            val k = 1.0 - highB
            0xff000000.toInt() or ((r0 * k).toInt() shl 16) or ((g0 * k).toInt() shl 8) or (b0 * k).toInt()
        } else {
            val k = 1.0 - highW
            val add = 255.0 * highW
            0xff000000.toInt() or ((r0 * k + add).toInt() shl 16) or ((g0 * k + add).toInt() shl 8) or (b0 * k + add).toInt()
        }
    }
}
