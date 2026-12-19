package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.i18n.LocaleChain
import moe.kiwi.thinkos.net.HttpRequest
import moe.kiwi.thinkos.net.HttpResponse
import moe.kiwi.thinkos.settings.*
import moe.kiwi.thinkos.update.UpdateJson
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

internal class LinkSettingsApi(
    private val store: SettingsStore,
    private val describer: SettingsDescriber,
    private val places: LinkPlaces,
    private val miracastReady: () -> Boolean,
) {
    fun handle(request: HttpRequest, route: String, client: LinkClient): HttpResponse {
        if (client.role != "owner") throw LinkFault(403, "forbidden")
        val locale = language(request.headers["accept-language"], Locale.getDefault())
        val response = try { LinkApi.json(dispatch(request, route, client.clientId, locale)) }
        catch (fault: LinkFault) { LinkApi.error(fault) }
        catch (_: IllegalArgumentException) { LinkApi.error(LinkFault(400, "bad_request")) }
        catch (_: org.json.JSONException) { LinkApi.error(LinkFault(400, "bad_request")) }
        return HttpResponse(response.status, response.headers + ("Content-Language" to locale.toLanguageTag()), response.body)
    }

    private fun dispatch(req: HttpRequest, route: String, client: String, locale: Locale): JSONObject {
        fun body() = UpdateJson.read(req.body, LinkLimits.jsonBytes, allowDecimal = true)
        if (route == "location/search" && req.method == "POST") return places.search(client, LinkLocationQuery.fromJson(body()).query, locale).toJson()
        if (route.startsWith("choices/") && req.method == "GET") return places.choices(route.removePrefix("choices/"), locale).toJson()
        return synchronized(store) {
            if (route == "settings" && req.method == "GET") return@synchronized JSONObject().put("scopes", org.json.JSONArray(describer.list(locale)))
            if (route == "location" && req.method == "POST") {
                match(req, SYSTEM)
                val values = places.select(client, body())
                writeValues(SYSTEM, values, fromPlace = true)
                return@synchronized LinkSettingsRevision(store.scopeRevision(SYSTEM)).toJson()
            }
            val parts = route.split('/')
            if (parts.size !in 2..3 || parts.first() != "settings") throw LinkFault(404, "not_found")
            val scope = store.scope(parts[1])?.takeIf { it.hasSettingsPage } ?: throw LinkFault(404, "not_found")
            when {
                parts.size == 2 && req.method == "GET" -> Unit
                parts.size == 2 && req.method == "PATCH" -> {
                    match(req, scope.id)
                    val values = LinkSettingsPatch.fromJson(body()).values
                    val patch = values.keys().asSequence().associateWith(values::get)
                    patch.keys.forEach { writable(scope, it) }
                    writeValues(scope.id, patch)
                }
                parts.last() == "reset" && parts.size == 3 && req.method == "POST" -> {
                    match(req, scope.id)
                    val selected = LinkSettingsReset.fromJson(body()).keys?.toSet()
                    selected?.forEach { writable(scope, it) }
                    val keys = (selected ?: scope.visibleFields.map { it.key }.filterNot { deviceOnly(scope.id, it) }).toMutableSet()
                    if (scope.id == SYSTEM && PLACE_NAME in keys) keys.addAll(LinkPlaces.parts.map { "location." + it })
                    try { store.resetKeys(scope.id, keys) { guard(scope.id, it) } }
                    catch (error: SettingError) { throw invalid(error, selected?.firstOrNull().orEmpty()) }
                }
                else -> throw LinkFault(404, "not_found")
            }
            describe(scope, locale)
        }
    }

    private fun match(req: HttpRequest, scope: String) {
        val header = req.headers["if-match"] ?: throw LinkFault(428, "rev_required")
        val revision = store.scopeRevision(scope)
        if (header != '"' + revision + '"') throw LinkFault(412, "rev_mismatch", rev = revision)
    }

    private fun writable(scope: SettingsScope, key: String) {
        if (key in scope.related) throw issue(key, "scope")
        val field = scope.fields[key] ?: throw issue(key, "unknown")
        if (field.hidden) throw LinkFault(404, "not_found")
        if (deviceOnly(scope.id, key)) throw LinkFault(403, "device_only")
    }

    fun writeValues(scope: String, values: Map<String, Any?>, fromPlace: Boolean = false) {
        validateValues(scope, values, fromPlace)
        try { store.setMany(scope, values) { guard(scope, it) } }
        catch (error: SettingError) { throw invalid(error, values.keys.firstOrNull().orEmpty()) }
    }

    fun validateValues(scope: String, values: Map<String, Any?>, fromPlace: Boolean): Map<String, Any> {
        if (scope == SYSTEM && PLACE_NAME in values && !fromPlace) throw issue(PLACE_NAME, "format")
        val issues = mutableListOf<LinkSettingIssue>()
        for ((key, value) in values) {
            val field = store.scope(scope)!!.fields.getValue(key)
            try {
                val normal = store.validate(scope, key, value)
                if (!(fromPlace && key.removePrefix("location.") in LinkPlaces.parts) && normal is Number && field.step != null && field.presets.none { it.toDouble() == normal.toDouble() }) {
                    val ticks = (normal.toDouble() - (field.min ?: 0.0)) / field.step
                    if (abs(ticks - round(ticks)) > 0.000001) issues += LinkSettingIssue(key, "step")
                }
            } catch (error: SettingError) { issues += invalid(error, key).fields.orEmpty() }
        }
        if (issues.isNotEmpty()) throw LinkFault(400, "invalid_settings", fields = issues)
        try { return store.validateMany(scope, values).also { guard(scope, it) } }
        catch (error: SettingError) { throw invalid(error, values.keys.firstOrNull().orEmpty()) }
    }

    fun restorePlace(input: Map<String, Any?>): Map<String, Any> {
        val schema = store.scope(SYSTEM)!!.fields
        val manual = JSONObject()
        for (part in LinkPlaces.parts - "mode") {
            val key = "location." + part
            manual.put(part, input.getOrElse(key) { schema.getValue(key).default })
        }
        val values = places.select("", JSONObject().put("manual", manual)).toMutableMap()
        if ("location.mode" in input) values["location.mode"] = store.validate(SYSTEM, "location.mode", input["location.mode"])
        return values
    }

    private fun guard(scope: String, values: Map<String, Any>) {
        if (SystemSettings.needsMiracastCheck(store, scope, values) && !miracastReady()) {
            throw LinkFault(503, "unavailable", fields = listOf(LinkSettingIssue(SystemSettings.Keys.CAST_MIRACAST, "module")))
        }
    }

    private fun describe(scope: SettingsScope, locale: Locale): JSONObject {
        val result = JSONObject(describer.describe(scope.id, locale)!!).put("rev", store.scopeRevision(scope.id))
        if (scope.id != SYSTEM) result.remove("sections")
        val fields = result.getJSONArray("fields")
        for (index in 0 until fields.length()) {
            val field = fields.getJSONObject(index)
            field.remove("searchUrl")
            val owner = field.getString("scope")
            if (deviceOnly(owner, field.getString("key"))) field.put("deviceOnly", true)
            if (owner == scope.id) field.remove("scope")
            if (field.optBoolean("secret")) { field.put("set", field.getBoolean("hasValue")); field.remove("hasValue") }
        }
        return result
    }

    companion object {
        val groups = setOf("settings", "location", "choices")
        private const val SYSTEM = SettingsStore.SYSTEM
        private const val PLACE_NAME = "location.name"
        private fun deviceOnly(scope: String, key: String) = scope == SYSTEM && (key == SystemSettings.Keys.LINK_ENABLED || key == SystemSettings.Keys.LINK_PORT)
        fun issue(key: String, reason: String) = LinkFault(400, "invalid_settings", fields = listOf(LinkSettingIssue(key.take(128), reason)))
        private fun invalid(error: SettingError, key: String): LinkFault {
            if (error.code in setOf("order", "time_window")) return LinkFault(400, "invalid_settings", fields = listOf("first", "second").map { LinkSettingIssue(error.args.getValue(it) as String, "constraint") })
            return issue(key, when (error.code) {
                "min", "max" -> "range"; "option", "required" -> "choice"; "time", "chars" -> "format"; else -> error.code
            })
        }
        fun language(header: String?, fallback: Locale): Locale {
            if (header == null || header.length > 512) return fallback
            val ranges = runCatching { Locale.LanguageRange.parse(header) }.getOrDefault(emptyList())
            for (range in ranges.filter { it.weight > 0 }) {
                if (range.range == "*") return fallback
                val locale = Locale.forLanguageTag(range.range)
                val tag = LocaleChain.candidates(locale).firstOrNull { it in LocaleChain.SHIPPED && (it != "en" || locale.language == "en") }
                if (tag != null) return Locale.forLanguageTag(tag)
            }
            return fallback
        }
    }
}
