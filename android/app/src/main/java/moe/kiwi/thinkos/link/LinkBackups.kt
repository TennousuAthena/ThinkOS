package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.core.DeckLayout
import moe.kiwi.thinkos.settings.SettingError
import moe.kiwi.thinkos.settings.SettingsStore
import moe.kiwi.thinkos.update.UpdateJson
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

internal class LinkBackups(
    private val store: SettingsStore,
    private val settings: LinkSettingsApi,
    private val layout: DeckLayout,
    private val safe: () -> Boolean,
    private val model: String,
    private val api: Long,
    private val installed: () -> List<LinkBackupPlugin>,
    private val installedIds: () -> Set<String>,
    private val available: (String) -> Boolean,
) {
    private fun place(key: String) = key.startsWith("location.") && key.substringAfter('.') in LinkPlaces.parts

    private fun eligible(scope: String, key: String, location: Boolean): Boolean {
        val field = store.scope(scope)?.fields?.get(key) ?: return false
        if (field.secret) return false
        if (scope != SettingsStore.SYSTEM) return !field.hidden
        if (place(key)) return location
        return !field.hidden && !key.startsWith("link.") && !key.startsWith("onboarding.") && !key.startsWith("location.")
    }

    fun export(location: Boolean): JSONObject = synchronized(store) {
        val local = store.overrides()
        val system = JSONObject()
        val plugins = JSONObject()
        for (scope in local.keys()) {
            val values = local.getJSONObject(scope)
            val filtered = if (scope == SettingsStore.SYSTEM) system else JSONObject()
            for (key in values.keys()) if (eligible(scope, key, location)) filtered.put(key, values.get(key))
            if (scope != SettingsStore.SYSTEM && filtered.length() > 0) plugins.put(scope, filtered)
        }
        val result = LinkBackup("thinkos-backup", 1, model, api, LinkBackupSettings(system, plugins), null, installed()).toJson()
            .put("deck", layout.configuration() ?: JSONObject.NULL)
        if (result.toString().toByteArray().size > LinkLimits.backupBytes) throw LinkFault(413, "too_large")
        result
    }

    fun restore(bytes: ByteArray, apply: Boolean): JSONObject {
        val root = try { UpdateJson.read(bytes, LinkLimits.backupBytes, allowDecimal = true) }
        catch (_: Exception) { throw malformed("json") }
        val raw = if (apply) root.optJSONObject("backup") ?: throw malformed("backup") else root
        val expected = if (apply) (root.opt("planId") as? String)?.takeIf(PLAN_ID::matches) ?: throw malformed("planId") else null
        val backup = try { LinkBackup.fromJson(raw) } catch (_: Exception) { throw malformed("backup") }
        val scopes = linkedMapOf(SettingsStore.SYSTEM to backup.settings.system)
        for (id in backup.settings.plugins.keys().asSequence().sorted()) {
            if (id == SettingsStore.SYSTEM || !PLUGIN_ID.matches(id)) throw malformed("settings.plugins")
            scopes[id] = backup.settings.plugins.optJSONObject(id) ?: throw malformed("settings.plugins")
        }
        if (scopes.values.sumOf { it.length() } > MAX_SETTING_KEYS) throw malformed("settings")
        if (backup.plugins.distinctBy { it.id }.size != backup.plugins.size) throw malformed("plugins")
        val ids = installedIds()
        val plugins = LinkRestorePlugins(backup.plugins.filter { it.id !in ids }.map { LinkMissingPlugin(it.id, it.version, available(it.id)) },
            backup.plugins.map { it.id }.filter { it in ids })
        return synchronized(store) { synchronized(layout) {
            val rejected = mutableListOf<LinkRestoreRejected>()
            val changes = mutableListOf<LinkSettingChange>()
            val writes = linkedMapOf<String, Map<String, Any>>()
            for ((scope, data) in scopes) {
                val definition = store.scope(scope)
                val values = data.keys().asSequence().sorted().associateWith(data::get).toMutableMap()
                val keys = values.keys.toList()
                if (keys.any { it.toByteArray().size > 128 }) throw malformed("settings.key")
                val initial = rejected.size
                for (key in keys) {
                    val reason = when {
                        scope != SettingsStore.SYSTEM && scope !in ids -> "not_installed"
                        key in definition?.related.orEmpty() -> "scope"
                        !eligible(scope, key, true) -> "unknown"
                        else -> continue
                    }
                    rejected += LinkRestoreRejected(scope, key, reason)
                }
                if (initial != rejected.size || values.isEmpty()) continue
                val withPlace = scope == SettingsStore.SYSTEM && keys.any(::place)
                val normalized = try {
                    if (withPlace) values.putAll(settings.restorePlace(values))
                    settings.validateValues(scope, values, withPlace)
                } catch (failure: LinkFault) {
                    rejected += failure.fields.orEmpty().ifEmpty { listOf(LinkSettingIssue(keys.first(), "format")) }.map { LinkRestoreRejected(scope, it.key, it.reason) }
                    continue
                } catch (_: SettingError) { rejected += LinkRestoreRejected(scope, "location.mode", "choice"); continue }
                for ((key, value) in normalized.toSortedMap()) {
                    val old = store.get(scope, key)
                    if (!equivalent(old, value)) changes += LinkSettingChange(scope, key, old, value)
                }
                if (changes.any { it.scope == scope }) writes[scope] = normalized
            }
            val deckBody = raw.optJSONObject("deck")
            val problems = mutableListOf<LinkDeckProblem>()
            if (deckBody != null) try { layout.validate(deckBody) }
            catch (failure: LinkFault) { problems.addAll(failure.problems ?: throw malformed("deck")) }
            catch (_: Exception) { throw malformed("deck") }
            val current = layout.configuration()
            val changeDeck = raw.has("deck") && problems.isEmpty() && (if (deckBody == null) layout.configured else canonical(deckBody) != canonical(current))
            val result = LinkRestorePlan("", LinkRestoreSettings(changes, rejected), LinkRestoreDeck(changeDeck, problems), plugins).toJson()
            val revision = JSONObject().put("settings", store.revision()).put("deck", layout.tag(safe()))
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical(JSONArray().put(raw).put(result).put(revision)).toByteArray(Charsets.UTF_8)).linkHex()
            result.put("planId", digest)
            if (result.toString().toByteArray(Charsets.UTF_8).size > LinkLimits.backupBytes) throw LinkFault(413, "too_large")
            if (expected == null) return@synchronized result
            if (expected != digest) throw LinkFault(409, "plan_changed")
            for ((scope, values) in writes) settings.writeValues(scope, values, scope == SettingsStore.SYSTEM && values.keys.any(::place))
            if (changeDeck) layout.modify(if (deckBody == null) "DELETE" else "PUT", "\"" + layout.tag(safe()) + "\"", deckBody, Locale.ROOT, safe())
            result.remove("planId")
            result.remove("plugins")
            result.put("applied", JSONObject().put("scopes", JSONArray(writes.keys.toList())).put("deck", changeDeck))
        } }
    }

    companion object {
        private const val MAX_SETTING_KEYS = 8192
        private val PLAN_ID = Regex("[0-9a-f]{64}")
        private val PLUGIN_ID = Regex("[a-z][a-z0-9-]{0,63}")
        private fun malformed(part: String) = LinkFault(400, "invalid_backup", problems = listOf(LinkDeckProblem(part, "format")))
        private fun equivalent(a: Any, b: Any) = if (a is Number && b is Number) a.toDouble() == b.toDouble() else a == b
        fun canonical(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            is Number -> JSONObject.numberToString(value)
            else -> value.toString()
        }
    }
}
