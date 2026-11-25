package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.plugin.PluginDiagnostic
import moe.kiwi.thinkos.settings.FieldType
import moe.kiwi.thinkos.settings.SettingField
import moe.kiwi.thinkos.settings.SettingsPersistence
import moe.kiwi.thinkos.settings.SettingsScope
import moe.kiwi.thinkos.settings.SettingsStore
import moe.kiwi.thinkos.settings.SystemSettings
import moe.kiwi.thinkos.update.UpdateComponentStatus
import moe.kiwi.thinkos.update.UpdateInstalledComponent
import moe.kiwi.thinkos.update.UpdateJson
import moe.kiwi.thinkos.update.UpdateModels
import moe.kiwi.thinkos.update.UpdateResultStatus
import moe.kiwi.thinkos.update.UpdateStatusDocument
import moe.kiwi.thinkos.update.UpdateSystemInventory
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LinkDiagnosticsTest {
    @get:Rule val temporary = TemporaryFolder()

    private val status = UpdateStatusDocument(
        schema = 1, phase = "available", channel = "stable", current_version = "1.0.0", current_code = 1_000_000,
        configured = true, can_check = true, can_download = true, can_install = false, downloaded = 0, size = 512,
        components = listOf(UpdateComponentStatus("timesync", "v1.1", 2, "current", installed_code = 2)),
        version = "1.0.1", code = 1_000_001, notes = "release-notes-sentinel",
        result = UpdateResultStatus("rolled_back", "1.0.0", 1_000_000, "result-message-sentinel", "result-notes-sentinel", "result-reason-sentinel"),
        inventory = UpdateSystemInventory("ready", listOf(UpdateInstalledComponent("timesync", 2))),
    )

    private fun readStatus(bytes: ByteArray) = UpdateModels.readUpdateStatusDocument(UpdateJson.read(bytes, LinkLimits.diagnosticsBytes))

    @Test fun reportOmitsPrivateSettingsUpdateTextPluginErrorsAndCrashMessages() {
        val store = SettingsStore(object : SettingsPersistence {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String, bytes: ByteArray) = Unit
        })
        val schema = File(System.getProperty("tzdata.dir") ?: "../../shared/tzdata").resolveSibling("schema/settings/system.json")
        store.register(SystemSettings.parse(schema.readText()))
        store.register(SettingsScope("probe", "Probe", mapOf(
            "credential" to SettingField("credential", FieldType.TEXT, "Credential", "", secret = true),
            "endpoint" to SettingField("endpoint", FieldType.TEXT, "Endpoint", ""),
        )))
        store.set("probe", "credential", "secret-sentinel")
        store.set("probe", "endpoint", "https://address-sentinel.invalid/private")
        store.set(SettingsStore.SYSTEM, "location.name", "location-sentinel")

        val crashDirectory = temporary.newFolder("crashes")
        val crash = crashDirectory.resolve("crash-42.log").apply { writeText("IllegalStateException: crash-message-sentinel") }
        val item = LinkPluginItem("probe", "plugin-name-sentinel", "1.0.0", "registry", true, pages = emptyList(), permissions = emptyList())
        val state = PluginDiagnostic("probe", "1.0.0", 0, false, "Lua error: plugin-error-sentinel")
        val publicStatus = UpdateModels.writeUpdateStatusDocument(status)
        val expectedUpdate = status.copy(notes = null, result = status.result!!.copy(message = "", notes = "", reason = null))

        for (logs in listOf(false, true)) {
            val report = LinkDiagnosticsReport.collect(crashDirectory, JSONObject().put("model", "starfire"), store,
                JSONObject().put("enabled", true).put("port", 8766).put("clients", 1), listOf(item), listOf(state),
                LinkStorageSpace(4096, 1024), publicStatus, logs)
            val body = LinkApi.json(report).body
            assertTrue(body.size <= LinkLimits.diagnosticsBytes)
            val text = body.toString(Charsets.UTF_8)
            assertFalse(text.contains("-sentinel"))
            val decoded = JSONObject(text)
            assertEquals(logs, decoded.has("logs"))
            val overrides = decoded.getJSONObject("overrides")
            val systemKeys = overrides.getJSONArray("system")
            assertEquals(listOf("location.name"), (0 until systemKeys.length()).map(systemKeys::getString))
            val pluginKeys = overrides.getJSONObject("plugins").getJSONArray("probe")
            assertEquals(listOf("endpoint"), (0 until pluginKeys.length()).map(pluginKeys::getString))
            val plugin = decoded.getJSONArray("plugins").getJSONObject(0)
            assertEquals("error", plugin.getString("state"))
            assertEquals("plugin_error", plugin.getString("error"))
            val crashes = decoded.getJSONObject("crashes")
            assertEquals(1, crashes.getInt("count"))
            val last = crashes.getJSONObject("last")
            assertEquals(setOf("at", "type"), last.keys().asSequence().toSet())
            assertEquals(crash.lastModified(), last.getLong("at"))
            assertEquals("uncaught", last.getString("type"))
            assertEquals(expectedUpdate, readStatus(decoded.getJSONObject("update").toString().toByteArray()))
        }
        assertEquals(status, readStatus(LinkApi.json(publicStatus).body))
    }

    @Test fun freeTextInCatalogComponentVersionStaysOnlyInThePublicUpdateStatus() {
        val component = status.components.single()
        for (label in listOf("https://component-sentinel.invalid/build", "Private Place", "192.0.2.7")) {
            val publicStatus = status.copy(components = listOf(component.copy(version = label)))
            val raw = UpdateModels.writeUpdateStatusDocument(publicStatus)
            val diagnostic = readStatus(LinkApi.json(LinkDiagnosticsReport.updateStatus(raw)).body)
            assertEquals(component.copy(version = ""), diagnostic.components.single())
            assertEquals(publicStatus, UpdateModels.readUpdateStatusDocument(raw))
        }
    }
}
