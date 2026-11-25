package moe.kiwi.thinkos.link

import android.content.Context
import android.os.Build
import moe.kiwi.thinkos.BuildConfig
import moe.kiwi.thinkos.plugin.PluginDiagnostic
import moe.kiwi.thinkos.plugin.PluginSchema
import moe.kiwi.thinkos.settings.SettingsStore
import moe.kiwi.thinkos.tz.Zones
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.TimeZone

internal object LinkDiagnosticsReport {
    private val componentVersion = Regex("""v?[0-9]+(?:\.[0-9]+){0,2}(?:-(?:alpha|beta|rc)[.-]?[0-9]+)?""")

    fun overrides(store: SettingsStore): JSONObject = synchronized(store) {
        val groups = store.overrides()
        val system = JSONArray()
        val plugins = JSONObject()
        for (scope in groups.keys()) {
            val fields = store.scope(scope)?.fields ?: continue
            val keys = if (scope == SettingsStore.SYSTEM) system else JSONArray()
            for (key in groups.getJSONObject(scope).keys().asSequence().sorted()) if (fields[key]?.secret == false) keys.put(key)
            if (scope != SettingsStore.SYSTEM && keys.length() > 0) plugins.put(scope, keys)
        }
        JSONObject().put("system", system).put("plugins", plugins)
    }

    fun updateStatus(status: JSONObject): JSONObject {
        val update = JSONObject(status, arrayOf("schema", "phase", "channel", "current_version", "current_code", "configured",
            "can_check", "can_download", "can_install", "downloaded", "size", "version", "code", "error", "blocked", "silent_install"))
        val components = status.getJSONArray("components")
        update.put("components", JSONArray().apply {
            for (index in 0 until components.length()) {
                val component = components.getJSONObject(index)
                val summary = JSONObject(component, arrayOf("id", "code", "state", "installed_code", "downloaded", "size", "result"))
                put(summary.put("version", component.getString("version").takeIf(componentVersion::matches).orEmpty()))
            }
        })
        status.optJSONObject("result")?.let { result ->
            update.put("result", JSONObject(result, arrayOf("kind", "version", "code")).put("message", "").put("notes", ""))
        }
        status.optJSONObject("inventory")?.let { inventory ->
            val modules = inventory.getJSONArray("modules")
            val installed = JSONArray()
            for (index in 0 until modules.length()) installed.put(JSONObject(modules.getJSONObject(index), arrayOf("id", "installed_code")))
            update.put("inventory", JSONObject(inventory, arrayOf("updater")).put("modules", installed))
        }
        return update
    }

    fun make(app: Context, settings: SettingsStore, link: JSONObject, items: List<LinkPluginItem>, states: List<PluginDiagnostic>,
             space: LinkStorageSpace, status: JSONObject, logs: Boolean): JSONObject {
        val device = JSONObject().put("model", Build.DEVICE).put("sdk", Build.VERSION.SDK_INT).put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
            .put("locale", Locale.getDefault().toLanguageTag()).put("timezone", JSONObject().put("thinkos", Zones.home().id).put("android", TimeZone.getDefault().id))
        return collect(File(app.filesDir, "crashes"), device, settings, link, items, states, space, status, logs)
    }

    fun collect(crashDirectory: File, device: JSONObject, settings: SettingsStore, link: JSONObject, items: List<LinkPluginItem>,
                states: List<PluginDiagnostic>, space: LinkStorageSpace, status: JSONObject, logs: Boolean): JSONObject {
        val current = states.associateBy { it.id }
        val summary = items.map { item ->
            val state = current[item.id]
            JSONObject().put("id", item.id).put("version", item.version).put("source", item.source).apply {
                put("state", when { state?.error != null -> "error"; state == null || state.disabled -> "stopped"; else -> "running" })
                if (state?.error != null) put("error", "plugin_error")
            }
        }
        val update = updateStatus(status)
        val modules = update.optJSONObject("inventory")?.optJSONArray("modules") ?: JSONArray()
        val versions = (0 until modules.length()).mapNotNull { index ->
            val module = modules.getJSONObject(index)
            val code = module.optInt("installed_code", -1)
            if (code <= 0) null else JSONObject().put("id", module.getString("id")).put("version", code.toString())
        }
        val crashes = crashDirectory.listFiles { file -> file.isFile && file.name.matches(Regex("crash-[0-9]+[.]log")) }.orEmpty()
        val history = if (logs) LinkHistory.read(0, 500) else null
        val result = LinkDiagnostics(System.currentTimeMillis(), JSONObject().put("version", BuildConfig.VERSION_NAME).put("code", BuildConfig.VERSION_CODE).put("api", PluginSchema.API),
            device, versions, link, summary, overrides(settings), JSONObject().put("count", crashes.size).put("last", crashes.maxOfOrNull { it.lastModified() }?.let { JSONObject().put("at", it).put("type", "uncaught") } ?: JSONObject.NULL),
            space, update, history?.let { (0 until it.length()).map(it::getJSONObject) }).toJson()
        if (result.toString().toByteArray().size > LinkLimits.diagnosticsBytes) throw LinkFault(413, "too_large")
        return result
    }
}
