package moe.kiwi.thinkos.tz

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Human-readable names for zones. City names come from the platform's CLDR data (ICU), which is
 * localised and maintained by the OS; ids it does not know fall back to the last part of the id.
 */
object ZoneNames {
    private const val MAX_CACHE_ENTRIES = 1024
    private val icuNames = ConcurrentHashMap<String, Any>()
    private val cityCache = ConcurrentHashMap<String, String>()
    private val countryCache = ConcurrentHashMap<String, String>()

    /** Overridable so unit tests need not load android.icu. */
    var cityLookup: (String, Locale) -> String? = { id, locale ->
        try {
            val tag = locale.toLanguageTag()
            val names = icuNames.getOrPut(tag) {
                if (icuNames.size >= 16) icuNames.clear()
                android.icu.text.TimeZoneNames.getInstance(locale)
            } as android.icu.text.TimeZoneNames
            names.getExemplarLocationName(id)
        } catch (_: Throwable) {
            null
        }
    }
        set(value) {
            field = value
            cityCache.clear()
        }

    /** Display order of the picker's groups; the label of each is an Android string `tz_area_<id lower-case>`. */
    val AREA_ORDER = listOf("Asia", "Europe", "America", "Africa", "Australia", "Pacific", "Atlantic", "Indian", "Antarctica", "Arctic", "Etc")

    fun city(id: String, locale: Locale = Locale.getDefault()): String {
        if (id == "Etc/UTC") return "UTC"
        val key = "${locale.toLanguageTag()}|$id"
        cityCache[key]?.let { return it }
        val resolved = cityLookup(id, locale)?.takeIf { it.isNotBlank() }
            ?: id.substringAfterLast('/').replace('_', ' ')
        if (cityCache.size >= MAX_CACHE_ENTRIES) cityCache.clear()
        cityCache[key] = resolved
        return resolved
    }

    /** The group an id belongs to: its first path segment (`Asia`, `Europe`, …, `Etc` for UTC). */
    fun area(id: String): String = id.substringBefore('/')

    fun country(code: String, locale: Locale = Locale.getDefault()): String {
        if (code.isEmpty()) return ""
        val key = "${locale.toLanguageTag()}|$code"
        countryCache[key]?.let { return it }
        val resolved = Locale("", code).getDisplayCountry(locale).ifBlank { code }
        if (countryCache.size >= MAX_CACHE_ENTRIES) countryCache.clear()
        countryCache[key] = resolved
        return resolved
    }
}
