package moe.kiwi.thinkos.link

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.kiwi.thinkos.net.HttpRequest
import moe.kiwi.thinkos.net.HttpResponse
import moe.kiwi.thinkos.plugin.PluginRuntime
import moe.kiwi.thinkos.update.UpdateJson
import moe.kiwi.thinkos.update.UpdateRuntime
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Locale

internal class LinkManagement(private val plugins: PluginRuntime, private val updates: UpdateRuntime,
                             private val jobs: LinkPluginJobs, private val revision: () -> String,
                             private val backups: (Set<String>) -> LinkBackups,
                             private val diagnostics: (List<LinkPluginItem>, Boolean) -> JSONObject) {
    fun handle(request: HttpRequest, route: String): HttpResponse {
        val locale = LinkSettingsApi.language(request.headers["accept-language"], Locale.getDefault())
        val query = mutableMapOf<String,String>()
        for (field in request.target.substringAfter('?', "").split('&').filter(String::isNotEmpty)) {
            val key = URLDecoder.decode(field.substringBefore('='), "UTF-8")
            require(query.put(key, URLDecoder.decode(field.substringAfter('=', ""), "UTF-8")) == null)
        }
        fun body() = UpdateJson.read(request.body, LinkLimits.jsonBytes)
        fun flag(key: String) = when (query[key]) { "1", "true" -> true; null, "0", "false" -> false; else -> throw LinkFault(400,"bad_request") }
        val response = try { runBlocking { withTimeout(30_000L) {
            val repo = plugins.companionRegistry
            suspend fun list() = LinkPluginList(revision(), plugins.companionItems(locale)).toJson()
            val id = route.substringAfter('/').substringBefore('/')
            when {
                route == "plugins" -> LinkApi.json(list())
                route == "plugins/catalog" -> {
                    val options = mutableMapOf<String, Any>("refresh" to flag("refresh"))
                    for (key in listOf("query", "tag")) query[key]?.let { options[key] = it }
                    for (key in listOf("offset", "limit")) query[key]?.let { options[key] = it.toIntOrNull() ?: throw LinkFault(400, "bad_request") }
                    val page = repo.catalog(options, locale)
                    LinkApi.json(JSONObject(page).put("error", page["error"] ?: JSONObject.NULL))
                }
                route.startsWith("plugins/") -> when (request.method) {
                    "DELETE" -> {
                        if (!repo.mutate("uninstall", id, registryOnly = true)) throw LinkFault(409, "not_removable")
                        LinkApi.json(list())
                    }
                    "PUT" -> {
                        if (!repo.changeAuto(id, LinkPluginAuto.fromJson(body()).on)) throw LinkFault(409, "not_removable")
                        LinkApi.json(list())
                    }
                    else -> {
                        val consent = try { if (request.body.isEmpty()) null else LinkPluginInstall.fromJson(body()).consent }
                        catch (_: Exception) { throw LinkFault(400, "invalid_args") }
                        jobs.start(route.substringAfterLast('/'), id, consent, locale)
                        LinkApi.json(LinkInstallAccepted("installing").toJson(), 202)
                    }
                }
                route == "update" -> LinkApi.json(JSONObject(updates.snapshot()))
                route.startsWith("update/") -> {
                    if (!updates.companion(route == "update/download")) throw LinkFault(409, "not_applicable")
                    LinkApi.json(JSONObject(), 202)
                }
                route == "diagnostics" -> LinkApi.json(diagnostics(plugins.companionItems(locale), flag("logs")))
                else -> {
                    val service = backups(plugins.companionItems(locale).mapTo(mutableSetOf()) { it.id })
                    LinkApi.json(if (route == "backup") service.export(flag("location")) else service.restore(request.body, route == "restore"))
                }
            }
        } } } catch (_: TimeoutCancellationException) { throw LinkFault(503, "unavailable") }
        return HttpResponse(response.status, response.headers + ("Content-Language" to locale.toLanguageTag()), response.body)
    }

    companion object {
        private val plugin = Regex("plugins/[a-z][a-z0-9-]{0,63}")
        private val install = Regex("plugins/[a-z][a-z0-9-]{0,63}/(install|update)")
        fun handles(method: String, route: String) = when (method) {
            "GET" -> route in setOf("plugins", "plugins/catalog", "update", "diagnostics", "backup")
            "POST" -> route in setOf("update/check", "update/download", "restore", "restore/preview") || install.matches(route)
            "PUT" -> route.endsWith("/auto") && plugin.matches(route.removeSuffix("/auto"))
            "DELETE" -> plugin.matches(route) && route != "plugins/catalog"
            else -> false
        }
    }
}
