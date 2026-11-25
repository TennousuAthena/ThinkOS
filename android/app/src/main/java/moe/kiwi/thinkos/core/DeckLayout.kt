package moe.kiwi.thinkos.core

import moe.kiwi.thinkos.link.*
import moe.kiwi.thinkos.plugin.PluginPage
import moe.kiwi.thinkos.update.UpdateJson
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID

internal class DeckLayout(
    private val file: File,
    private val defaults: LinkDeckDefaults,
    private val title: (PluginPage, Locale) -> String,
    private val changed: () -> Unit,
) {
    data class Effective(val order: List<String>, val hidden: List<String>, val roles: LinkDeckRoles)
    private var catalog = emptyMap<String, PluginPage>()
    private var available = emptyMap<String, PluginPage>()
    private var config = if (file.isFile) runCatching {
        require(file.length() <= LinkLimits.jsonBytes)
        decode(UpdateJson.read(file.readBytes(), LinkLimits.jsonBytes))
    }.getOrNull() else null
    @Volatile var configured = file.isFile; private set
    @Volatile var revision = UUID.randomUUID().toString(); private set
    @Volatile private var factory = resolve(null)
    @Volatile private var selected = factory

    fun effective(safe: Boolean) = if (safe) factory else selected

    fun tag(safe: Boolean) = if (safe) revision + "-safe" else revision

    @Synchronized fun catalog(pages: List<PluginPage>) {
        catalog = pages.associateBy { it.key }
        val next = catalog.filterValues(::navigable)
        val different = next.keys.toList() != available.keys.toList() || next.any { (key, page) ->
            val old = available[key]
            old?.roles != page.roles || old.title != page.title || old.titleKey != page.titleKey
        }
        available = next
        if (different) publish()
    }

    private fun resolve(input: LinkDeckConfig?): Effective {
        fun role(name: String, requested: String?, original: String?): String? =
            listOfNotNull(requested, original).firstOrNull { name in available[it]?.roles.orEmpty() }
        val roles = LinkDeckRoles(role("home", input?.roles?.home, defaults.roles.home),
            role("ambient", input?.roles?.ambient, defaults.roles.ambient), role("sleep", input?.roles?.sleep, defaults.roles.sleep))
        val hidden = input?.hidden.orEmpty().filter { it in available && it != roles.home }
        val order = (input?.order.orEmpty() + defaults.order + available.keys).distinct().filter { it in available && it !in hidden }
        return Effective(order, hidden, roles)
    }

    private fun publish() {
        factory = resolve(null)
        selected = config?.let(::resolve) ?: factory
        revision = UUID.randomUUID().toString()
        changed()
    }

    @Synchronized fun describe(locale: Locale, safe: Boolean): LinkDeckDescription {
        val view = effective(safe)
        return LinkDeckDescription(tag(safe), view.order, view.hidden, view.roles, defaults, available.values.map {
            LinkDeckPage(it.key, it.pluginId, title(it, locale), it.roles, it.key in view.order)
        })
    }

    @Synchronized fun configuration(): JSONObject? = config?.toJson()

    @Synchronized fun validate(body: JSONObject): LinkDeckConfig {
        val next = decode(body)
        val problems = mutableListOf<LinkDeckProblem>()
        fun checkPage(key: String, role: String? = null) {
            val reason = when {
                key !in catalog -> "unknown_page"
                key !in available -> "not_navigable"
                role != null && role !in available.getValue(key).roles -> "role_not_declared"
                else -> return
            }
            problems += LinkDeckProblem(key, reason)
        }
        (next.order.orEmpty() + next.hidden.orEmpty()).forEach { checkPage(it) }
        next.roles?.let { roles ->
            roles.home?.let { checkPage(it, "home") }
            roles.ambient?.let { checkPage(it, "ambient") }
            roles.sleep?.let { checkPage(it, "sleep") }
        }
        val home = next.roles?.home ?: factory.roles.home
        if (home != null && home in next.hidden.orEmpty()) problems += LinkDeckProblem(home, "home_hidden")
        if (problems.isNotEmpty()) throw LinkFault(400, "invalid_deck", problems = problems.distinct())
        return next
    }

    @Synchronized fun modify(method: String, tag: String?, body: JSONObject?, locale: Locale, safe: Boolean): LinkDeckDescription {
        if (tag == null) throw LinkFault(428, "rev_required")
        val current = tag(safe)
        if (tag != "\"" + current + "\"") throw LinkFault(412, "rev_mismatch", rev = current)
        if (method == "DELETE") reset() else {
            val next = validate(requireNotNull(body))
            val data = next.toJson().toString().toByteArray(Charsets.UTF_8)
            val temp = File(file.parentFile, file.name + ".new")
            try {
                FileOutputStream(temp).use { output -> output.write(data); output.fd.sync() }
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { temp.delete() }
            config = next
            configured = true
            publish()
        }
        return describe(locale, safe)
    }

    @Synchronized fun reset() {
        if (!configured) return
        Files.deleteIfExists(file.toPath())
        config = null
        configured = false
        publish()
    }

    companion object {
        private fun navigable(page: PluginPage) = !page.app && !page.live && page.roles.none { it in setOf("panel", "settings", "onboarding") }
        private fun decode(body: JSONObject): LinkDeckConfig {
            require(body.keys().asSequence().all { it in setOf("order", "hidden", "roles") })
            val invalidRoles = body.optJSONObject("roles")?.keys()?.asSequence()?.filterNot { it in setOf("home", "ambient", "sleep") }?.toList().orEmpty()
            if (invalidRoles.isNotEmpty()) throw LinkFault(400, "invalid_deck", problems = invalidRoles.map { LinkDeckProblem(it, "role_not_declared") })
            if ((body.optJSONArray("order")?.length() ?: 0) + (body.optJSONArray("hidden")?.length() ?: 0) > 64) throw LinkFault(413, "too_many_items")
            val parsed = LinkDeckConfig.fromJson(body)
            val keys = parsed.order.orEmpty() + parsed.hidden.orEmpty()
            val seen = mutableSetOf<String>()
            val duplicates = keys.filterNot(seen::add).distinct()
            if (duplicates.isNotEmpty()) throw LinkFault(400, "invalid_deck", problems = duplicates.map { LinkDeckProblem(it, "duplicate") })
            return parsed
        }
    }
}
