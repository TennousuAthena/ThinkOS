package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.location.PlaceResult
import moe.kiwi.thinkos.location.PlaceSearch
import moe.kiwi.thinkos.settings.RegionOptions
import moe.kiwi.thinkos.tz.ZoneNames
import moe.kiwi.thinkos.tz.Zones
import org.json.JSONObject
import java.text.Collator
import java.util.Locale
import java.util.UUID

internal class LinkPlaces(
    private val now: () -> Long,
    private val endpoint: () -> String,
    private val emptyLabel: (String, Locale) -> String,
    private val online: (String, String, Locale) -> List<PlaceResult> = PlaceSearch::search,
    private val offline: (String, Locale) -> List<PlaceResult> = { text, locale -> PlaceSearch.offline(text, locale) },
    private val canonical: (String) -> String? = Zones::canonical,
) {
    private class Search(val owner: String, val expires: Long, val places: List<PlaceResult>)
    private val searches = linkedMapOf<String, Search>()
    private val lastQuery = mutableMapOf<String, Long>()

    fun search(client: String, text: String, locale: Locale): LinkPlaceResults {
        val query = text.trim()
        require(query.toByteArray(Charsets.UTF_8).size in 1..80)
        synchronized(this) {
            val stamp = now()
            searches.entries.removeAll { it.value.expires <= stamp }
            lastQuery.entries.removeAll { stamp - it.value >= 1000 }
            lastQuery[client]?.let { throw LinkFault(429, "rate_limited", 1000 - (stamp - it)) }
            lastQuery[client] = stamp
        }
        var offlineUsed = false
        val results = try { online(endpoint(), query, locale) } catch (_: Exception) { offlineUsed = true; offline(query, locale) }.take(20)
        val id = UUID.randomUUID().toString()
        if (results.isNotEmpty()) synchronized(this) {
            if (searches.size >= LinkLimits.clients * 601) throw LinkFault(503, "busy", 1000)
            searches[id] = Search(client, now() + 600_000, results)
        }
        return LinkPlaceResults(results.mapIndexed { index, result -> LinkPlaceOption(id + "." + index, result.location.name, result.detail.ifBlank { null }) }, offlineUsed)
    }

    fun select(client: String, body: JSONObject): Map<String, Any> {
        require(body.length() == 1)
        val selected = LinkPlaceSelection.fromJson(body)
        val values = if (selected.placeId != null) {
            val id = selected.placeId
            val result = synchronized(this) {
                val search = searches[id.substringBeforeLast('.')]
                if (search?.owner != client || search.expires <= now()) null else id.substringAfterLast('.').toIntOrNull()?.let(search.places::getOrNull)
            } ?: throw LinkFault(404, "not_found")
            result.formValue().filterKeys { it in parts }
        } else {
            val manual = selected.manual ?: throw LinkFault(400, "bad_request")
            require(manual.keys().asSequence().all { it in parts && it != "mode" })
            fun number(key: String): Double = (manual.opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() }
                ?: throw LinkSettingsApi.issue("location." + key, "type")
            val zone = (manual.opt("timezone") as? String)?.trim() ?: throw LinkSettingsApi.issue("location.timezone", "type")
            val name = (manual.opt("name") as? String)?.trim() ?: throw LinkSettingsApi.issue("location.name", "type")
            mapOf("mode" to "manual", "name" to name, "latitude" to number("latitude"), "longitude" to number("longitude"),
                "elevation" to if (manual.has("elevation")) number("elevation") else 0.0,
                "timezone" to (if (zone.isEmpty()) "" else canonical(zone) ?: throw LinkSettingsApi.issue("location.timezone", "choice")))
        }
        return values.mapKeys { "location." + it.key }
    }

    fun choices(source: String, locale: Locale): LinkSettingChoices {
        val values = when (source) {
            "region" -> RegionOptions.codes().map { LinkSettingOption(it, ZoneNames.country(it, locale)) }
            "timezone" -> Zones.database?.zones.orEmpty().map { LinkSettingOption(it.id, ZoneNames.city(it.id, locale), ZoneNames.country(it.country, locale)) }
            else -> throw LinkFault(404, "not_found")
        }
        val collator = Collator.getInstance(locale)
        return LinkSettingChoices(listOf(LinkSettingOption("", emptyLabel(source, locale))) + values.sortedWith { left, right -> collator.compare(left.label, right.label) })
    }

    companion object { val parts = setOf("mode", "name", "latitude", "longitude", "elevation", "timezone") }
}
