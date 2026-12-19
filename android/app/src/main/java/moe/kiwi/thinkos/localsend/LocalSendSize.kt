package moe.kiwi.thinkos.localsend

/**
 * File sizes as people write them in every language: `812 B`, `1.2 KB`, `31.5 MB`, `4.3 GB`. The units are the same Latin
 * letters and the digits the same ASCII ones whatever the device language is (Android's own formatter spells the unit out in
 * the language, and "千字节" next to "KB" on a phone is noise). Steps of 1000, as Android's formatter and the phone's file
 * manager do. One decimal below 100, none above, and no ".0". Whole-number arithmetic only: no binary rounding at the edges.
 */
internal object LocalSendSize {
    private val UNITS = arrayOf("B", "KB", "MB", "GB")
    private val POW = longArrayOf(1, 1_000, 1_000_000, 1_000_000_000)
    private const val LIMIT = 1_000_000_000_000_000L

    /** The unit [bytes] is shown in: the largest whose whole number stays below 1000 once rounded. */
    fun unitOf(bytes: Long): Int {
        val value = bytes.coerceIn(0, LIMIT)
        var unit = 0
        while (unit < UNITS.lastIndex && (value + POW[unit] / 2) / POW[unit] >= 1000) unit++
        return unit
    }

    private fun number(bytes: Long, unit: Int): String {
        val value = bytes.coerceIn(0, LIMIT)
        if (unit == 0) return value.toString()
        val tenths = (value * 10 + POW[unit] / 2) / POW[unit]
        if (tenths >= 1000) return ((value + POW[unit] / 2) / POW[unit]).toString()
        return if (tenths % 10 == 0L) (tenths / 10).toString() else (tenths / 10).toString() + "." + (tenths % 10)
    }

    fun format(bytes: Long): String { val unit = unitOf(bytes); return number(bytes, unit) + " " + UNITS[unit] }

    /** `12.4 / 31.5 MB`: both numbers in the unit of the total, the unit written once. */
    fun progress(done: Long, total: Long): String {
        val unit = unitOf(total)
        return number(done.coerceIn(0, total.coerceAtLeast(0)), unit) + " / " + number(total, unit) + " " + UNITS[unit]
    }
}
