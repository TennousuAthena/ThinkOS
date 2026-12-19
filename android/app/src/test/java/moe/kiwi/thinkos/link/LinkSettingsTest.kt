package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.i18n.Labels
import moe.kiwi.thinkos.location.DeviceLocation
import moe.kiwi.thinkos.location.LocationProvider
import moe.kiwi.thinkos.location.PlaceResult
import moe.kiwi.thinkos.net.HttpRequest
import moe.kiwi.thinkos.net.HttpServer
import moe.kiwi.thinkos.settings.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

class LinkSettingsTest {
    private val shared = File(System.getProperty("tzdata.dir") ?: "../../shared/tzdata").parentFile!!
    private val store = SettingsStore(object : SettingsPersistence {
        override fun read(name: String): ByteArray? = null
        override fun write(name: String, bytes: ByteArray) = Unit
    })
    private val describe = SettingsDescriber(store, Labels({ it }) { _, key, _, _ -> key }) { id, _ -> id }
    private var clock = 0L
    private val places = LinkPlaces({ clock }, { "offline" }, { _, _ -> "Default" }, { _, _, _ -> error("offline") },
        { _, _ -> listOf(PlaceResult(DeviceLocation("Hong Kong",22.3,114.2,0.0,"Asia/Hong_Kong","manual"),"HK")) }, { it })
    private var miracastReady = false
    private val api = LinkSettingsApi(store, describe, places) { miracastReady }
    private val owner = LinkClient("owner", "Test", "macos", "owner", 0, 0, false)

    init {
        store.register(SystemSettings.parse(shared.resolve("schema/settings/system.json").readText()))
        for (directory in shared.parentFile!!.resolve("plugins").listFiles().orEmpty()) {
            val path = directory.resolve("manifest.json")
            if (!path.isFile) continue
            val manifest = JSONObject(path.readText())
            val declared = manifest.optJSONObject("settings") ?: JSONObject()
            val related = manifest.optJSONArray("related") ?: JSONArray()
            if (declared.length() + related.length() == 0) continue
            store.register(SettingsScope(manifest.getString("id"), directory.name, declared.keys().asSequence().associateWith {
                SettingField.parse(it, declared.getJSONObject(it), false)
            }, related = List(related.length(), related::getString)))
        }
    }

    @Test fun backupMergesValidScopesAndPreservesPrivateState() {
        val temp = java.nio.file.Files.createTempDirectory("link-backup").toFile()
        try {
            val layout = moe.kiwi.thinkos.core.DeckLayout(File(temp, "deck.json"), LinkDeckDefaults(emptyList(), LinkDeckRoles()), { page, _ -> page.title }) {}
            val backups = LinkBackups(store, api, layout, { false }, "test", 15, { emptyList() }, { store.scopes().mapTo(mutableSetOf()) { it.id } }, { false })
            fun preview(raw: JSONObject) = backups.restore(raw.toString().toByteArray(), false)
            fun apply(raw: JSONObject, plan: JSONObject) = backups.restore(JSONObject().put("planId", plan.getString("planId")).put("backup", raw).toString().toByteArray(), true)
            val system = SettingsStore.SYSTEM
            val location = "p4-private-location"
            val address = "https://private-address.invalid/sentinel"
            store.set(system,"location.name",location); store.set(system,"location.search_url",address)
            store.set(system,"link.storage_reserve_mb",2048); store.set(system,"units.system","imperial")
            val backup = backups.export(false)
            val values = backup.getJSONObject("settings").getJSONObject("system")
            assertEquals(setOf("units.system"),values.keys().asSequence().toSet())
            assertFalse(backup.toString().contains(location)); assertFalse(backup.toString().contains(address))
            assertFalse(LinkDiagnosticsReport.overrides(store).toString().contains(location))
            assertEquals(location, backups.export(true).getJSONObject("settings").getJSONObject("system").getString("location.name"))
            store.set(system,"units.system","metric")
            val plan = preview(backup)
            val malformedId = JSONObject().put("planId", "short").put("backup", backup)
            assertEquals("invalid_backup", assertThrows(LinkFault::class.java) {
                backups.restore(malformedId.toString().toByteArray(), true)
            }.code)
            store.set(system,"link.storage_reserve_mb",1500)
            assertEquals("plan_changed", (runCatching { apply(backup,plan) }.exceptionOrNull() as LinkFault).code)
            val plugin = backup.getJSONObject("settings").getJSONObject("plugins")
            plugin.put("not-installed",JSONObject().put("unknown",true))
            apply(backup,preview(backup)); assertEquals("imperial", store.get(system,"units.system"))
            assertEquals(location, store.get(system,"location.name")); assertEquals(address, store.get(system,"location.search_url"))
            values.put("units.system","metric").put("link.enabled",true)
            val rejected = preview(backup)
            assertEquals(2, rejected.getJSONObject("settings").getJSONArray("rejected").length())
            apply(backup,rejected); assertEquals("imperial",store.get(system,"units.system"))
            layout.modify("PUT", "\""+layout.revision+"\"", JSONObject(), Locale.ROOT, false)
            backup.remove("deck"); apply(backup,preview(backup)); assertTrue(layout.configured)
            backup.put("deck",JSONObject.NULL); apply(backup,preview(backup)); assertFalse(layout.configured)
            for (input in listOf("{}", "{bad", "{\"format\":1,\"format\":1}", "[".repeat(24)+"]".repeat(24), " ".repeat(LinkLimits.backupBytes+1))) {
                assertEquals("invalid_backup",(runCatching { backups.restore(input.toByteArray(),false) }.exceptionOrNull() as LinkFault).code)
            }
        } finally { temp.deleteRecursively() }
    }

    private fun call(method: String, route: String, values: JSONObject = JSONObject(), rev: String? = null, client: LinkClient = owner): Pair<Int, JSONObject> {
        val headers = mutableMapOf("accept-language" to "de, en-US;q=0.8")
        if (rev != null) headers["if-match"] = '"' + rev + '"'
        val response = api.handle(HttpRequest(method, route, headers, values.toString().toByteArray(), InetAddress.getLoopbackAddress()), route, client)
        assertEquals("en", response.headers.toMap()["Content-Language"])
        return response.status to JSONObject(response.body.toString(Charsets.UTF_8))
    }

    private fun patch(scope: String, values: Map<String, Any>, rev: String = store.scopeRevision(scope)) =
        call("PATCH", "settings/" + scope, JSONObject().put("values", JSONObject(values)), rev)

    private fun fields(page: JSONObject) = page.getJSONArray("fields").let { array -> List(array.length(), array::getJSONObject) }
    private fun tree(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { tree(value[it]) }
        is JSONArray -> List(value.length()) { tree(value[it]) }
        is Number -> value.toDouble()
        else -> value
    }

    private fun reveal(scope: SettingsScope, key: String) {
        val dep = scope.fields.getValue(key).depends ?: return
        reveal(scope, dep.key)
        val parent = scope.fields.getValue(dep.key)
        val choices = dep.values + parent.choices.map { it.value } + listOf(parent.default, true, false, "fixture")
        val choice = choices.first { dep.matches(it) && runCatching { store.validate(scope.id, dep.key, it) }.isSuccess }
        store.set(scope.id, dep.key, choice)
    }

    private fun assertNativeRow(scope: String, owner: String, key: String, response: JSONObject): JSONObject {
        val native = fields(JSONObject(describe.describe(scope, Locale.ENGLISH)!!)).single { it["key"] == key && it["scope"] == owner }
        val remote = fields(response).single { it["key"] == key && it.optString("scope", scope) == owner }
        if (native.optString("source") == "place") {
            assertEquals(store.get(SettingsStore.SYSTEM, SystemSettings.Keys.LOCATION_SEARCH_URL), native.remove("searchUrl"))
            assertTrue(native.getJSONObject("place").length() > 0)
        }
        if (scope == owner) native.remove("scope")
        if (native.optBoolean("secret")) native.put("set", native.remove("hasValue"))
        if (owner == "system" && key in setOf("link.enabled", "link.port")) native.put("deviceOnly", true)
        assertEquals("$scope/$owner/$key", tree(native), tree(remote))
        return remote
    }

    private fun differentValue(field: SettingField): Any = when (field.type) {
        FieldType.BOOL -> !(field.default as Boolean)
        FieldType.TIME -> if (field.default == "03:35") "15:15" else "03:35"
        FieldType.TEXT -> listOf("fixture", "second").map { it.take(field.maxLength) }.first { it != field.default }
        FieldType.NUMBER -> {
            val minimum = requireNotNull(field.min)
            if ((field.default as Number).toDouble() != minimum) minimum else minimum + (field.step ?: 1.0)
        }
        FieldType.CHOICE -> when (field.source) {
            "timezone" -> listOf("Europe/Paris", "Asia/Hong_Kong")
            "region" -> listOf("DE", "HK")
            else -> field.choices.map { it.value }
        }.first { it != field.default }
    }

    @Test fun everyFactoryFieldUsesTheNativeDescriptorAndStore() {
        miracastReady = true
        for (scope in store.scopes().filter { it.hasSettingsPage }) {
            for (field in scope.visibleFields) {
                val key = field.key
                val label = scope.id + "/" + key
                reveal(scope, key)
                val path = "settings/" + scope.id
                val page = call("GET", path).second
                val original = assertNativeRow(scope.id, scope.id, key, page)
                if (original.optBoolean("deviceOnly") || field.source == "place") continue
                val value = differentValue(field)
                val (status, updated) = patch(scope.id, mapOf(key to value), page.getString("rev"))
                assertEquals(label, 200, status)
                assertEquals(label, tree(value), tree(store.get(scope.id, key)))
                val changed = assertNativeRow(scope.id, scope.id, key, updated)
                assertTrue(label, changed.getBoolean("overridden"))
                assertEquals(label, if (field.secret) "" else tree(value), tree(changed["value"]))
                val request = JSONObject().put("keys", JSONArray(listOf(key)))
                val (resetStatus, reset) = call("POST", "$path/reset", request, updated.getString("rev"))
                assertEquals(label, 200, resetStatus)
                assertEquals(label, tree(field.default), tree(store.get(scope.id, key)))
                assertFalse(label, assertNativeRow(scope.id, scope.id, key, reset).getBoolean("overridden"))
            }
            for (related in scope.related) {
                reveal(store.scope("system")!!, related)
                assertNativeRow(scope.id, "system", related, call("GET", "settings/" + scope.id).second)
            }
        }
    }

    @Test fun scopeResetProtectsOtherOwnersAndGuardedFieldsAndSecretNeverLeaves() {
        val declarations = mapOf("private" to SettingField("private", FieldType.TEXT,"Key","",secret=true), "hidden" to SettingField("hidden",FieldType.TEXT,"Hidden","",hidden=true))
        store.register(SettingsScope("newplugin","Plugin",declarations,related=listOf("units.system")))
        assertTrue(call("GET","settings").second.toString().contains("newplugin"))
        val sentinel = "test-only-private-value"
        val saved = patch("newplugin",mapOf("private" to sentinel))
        assertEquals(200,saved.first); assertFalse(saved.second.toString().contains(sentinel)); assertTrue(fields(saved.second).first { it["key"] == "private" }.getBoolean("set"))
        assertEquals("system", fields(saved.second).first { it["key"] == "units.system" }.getString("scope"))
        store.set("newplugin","hidden","keep")
        assertEquals(404,patch("newplugin",mapOf("hidden" to "x")).first)
        assertEquals("scope",patch("newplugin",mapOf("units.system" to "metric")).second.getJSONObject("error").getJSONArray("fields").getJSONObject(0)["reason"])
        store.set("system","link.enabled",true); store.set("system","link.port",8770)
        assertEquals(403,patch("system",mapOf("link.enabled" to false)).first)
        val values = JSONObject().put("keys",JSONArray(listOf("link.enabled","units.system")))
        assertEquals(403,call("POST","settings/system/reset",values,store.scopeRevision("system")).first)
        assertEquals(200,call("POST","settings/system/reset",rev=store.scopeRevision("system")).first)
        assertEquals(true,store.get("system","link.enabled")); assertEquals(8770L,store.get("system","link.port"))
        assertEquals(200,call("POST","settings/newplugin/reset",rev=store.scopeRevision("newplugin")).first)
        assertEquals("keep",store.get("newplugin","hidden")); assertEquals("",store.get("newplugin","private"))
        assertEquals(403, assertThrows(LinkFault::class.java) { call("GET","settings",client=owner.copy(role="control")) }.status)
    }

    @Test fun mixedResetListsAreAtomicAndWholePluginResetPreservesRelatedSystemOverrides() {
        store.set("system", "units.system", "imperial")
        store.set("system", "link.enabled", true)
        store.set("system", "link.port", 8770)
        store.set("weather", "heat", 37)
        fun rejected(scope: String, keys: List<String>, status: Int): JSONObject {
            val revision = store.scopeRevision(scope)
            val result = call("POST", "settings/$scope/reset", JSONObject().put("keys", JSONArray(keys)), revision)
            assertEquals(status, result.first)
            assertEquals(revision, store.scopeRevision(scope))
            return result.second.getJSONObject("error")
        }
        for (key in listOf("link.enabled", "link.port")) {
            assertEquals("device_only", rejected("system", listOf("units.system", key), 403)["code"])
        }
        assertEquals("not_found", rejected("system", listOf("units.system", "location.search_url"), 404)["code"])
        val related = rejected("weather", listOf("heat", "units.system"), 400).getJSONArray("fields").getJSONObject(0)
        assertEquals("scope", related["reason"])
        assertEquals("units.system", related["key"])
        assertEquals(37L, store.get("weather", "heat"))
        val (status, page) = call("POST", "settings/weather/reset", rev = store.scopeRevision("weather"))
        assertEquals(200, status)
        assertEquals(tree(call("GET", "settings/weather").second), tree(page))
        assertEquals(35L, store.get("weather", "heat"))
        assertEquals("imperial", assertNativeRow("weather", "system", "units.system", page)["value"])
        assertEquals(true, store.get("system", "link.enabled"))
        assertEquals(8770L, store.get("system", "link.port"))
    }

    @Test fun secretNeverAppearsInHttpResponsesEventFramesOrNetworkLogs() {
        val scope = "privateplugin"
        val field = SettingField("credential", FieldType.TEXT, "Credential", "", maxLength = 48, secret = true)
        store.register(SettingsScope(scope, scope, mapOf(field.key to field)))
        val logs = ConcurrentLinkedQueue<String>()
        val loopback = InetAddress.getLoopbackAddress()
        val events = LinkEvents(System::currentTimeMillis, { count ->
            LinkState(1, "AWAKE", "day", "DARK", "clock.face", LinkVolume(0, true), LinkBrightness(60), null, LinkConnectionCount(count.toLong()))
        }, { logs.add(it) })
        events.trackSettings({ mapOf(scope to store.scopeRevision(scope)) }, { setOf(owner.clientId) })
        val server = HttpServer({ it.isLoopbackAddress }, { request ->
            if (request.target.startsWith("/events?")) events.upgrade(request, request.target.substringAfter('?'))
            else api.handle(request, request.target.removePrefix("/"), owner)
        }, { logs.add(it) }, bodyLimit = { _, _ -> 2048 })
        val marker = "test-value-" + java.util.UUID.randomUUID()
        try {
            val port = server.start(0, loopback)
            fun request(method: String, text: String? = null): Pair<Int, JSONObject> {
                val body = text?.let { JSONObject().put("values", JSONObject().put(field.key, it)).toString() }.orEmpty().toByteArray()
                val headers = listOf("$method /settings/$scope HTTP/1.1", "Host: localhost", "Connection: close",
                    "If-Match: \"" + store.scopeRevision(scope) + "\"", "Content-Length: " + body.size, "", "").joinToString("\r\n")
                return Socket(loopback, port).use { socket ->
                    socket.soTimeout = 4000
                    socket.getOutputStream().apply { write(headers.toByteArray()); write(body) }
                    val response = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
                    assertFalse(response.contains(marker))
                    response.substringBefore("\r\n").split(' ')[1].toInt() to JSONObject(response.substringAfter("\r\n\r\n"))
                }
            }
            withEventStream(port, events.issue(owner.clientId, 1).ticket) { _, input ->
                assertEquals(200, request("PATCH", marker).first)
                assertEquals(marker, store.get(scope, field.key))
                assertEquals(400, request("PATCH", marker + "invalid").first)
                val row = fields(request("GET").second).single()
                assertEquals("", row["value"]); assertEquals("", row["default"]); assertTrue(row.getBoolean("set"))
                val (opcode, bytes) = input.readEventFrame()
                assertEquals(1, opcode)
                val raw = bytes.toString(Charsets.UTF_8)
                assertFalse(raw.contains(marker))
                val event = JSONObject(raw)
                assertEquals(setOf("type", "scope", "rev"), event.keys().asSequence().toSet())
                assertEquals("settings", event["type"]); assertEquals(scope, event["scope"])
                assertEquals(store.scopeRevision(scope), event["rev"])
            }
        } finally { events.stop(); server.stop() }
        assertFalse(logs.any { marker in it })
    }

    @Test fun hiddenFieldsNeverBecomeRowsAndHiddenStringsStayOutOfAllSettingsDescriptions() {
        val scopes = store.scopes()
        fun exposed(hidden: SettingField, owner: String, value: String): Set<String> {
            val matches = mutableSetOf<String>()
            fun inspect(path: String, data: Any?) {
                when (data) {
                    is JSONObject -> data.keys().forEach { key ->
                        if (value in key) matches.add("$path/$key (key)")
                        inspect("$path/$key", data[key])
                    }
                    is JSONArray -> (0 until data.length()).forEach { index -> inspect("$path/$index", data[index]) }
                    is String -> if (value in data) matches.add(path)
                }
            }
            val publicPlaceMember = when (hidden.key) {
                SystemSettings.Keys.LOCATION_MODE -> "source"
                SystemSettings.Keys.LOCATION_TIMEZONE -> "timezone"
                else -> null
            }
            inspect("settings", call("GET", "settings").second)
            for (scope in scopes.filter { it.hasSettingsPage }) {
                val page = call("GET", "settings/" + scope.id).second
                val rows = fields(page)
                page.remove("fields"); inspect(scope.id,page)
                for (row in rows) {
                    val key = row.getString("key")
                    val source = row.optString("scope",scope.id)
                    assertFalse(owner + "/" + hidden.key, key == hidden.key && source == owner)
                    if (owner == "system" && source == "system" && key == SystemSettings.Keys.LOCATION_NAME && publicPlaceMember != null) {
                        val place = row.getJSONObject("place")
                        if (place.opt(publicPlaceMember) == value) place.remove(publicPlaceMember)
                    }
                    inspect(scope.id + "/" + source + "/" + key,row)
                }
            }
            return matches
        }
        for (scope in scopes) for (field in scope.fields.values.filter { it.hidden && it.default is String }) {
            val value = when (field.type) {
                FieldType.TEXT -> ("probe-" + field.key.replace('.', '-')).take(field.maxLength)
                FieldType.TIME -> "03:35"
                FieldType.CHOICE -> field.choices.firstOrNull { it.value != field.default }?.value ?: "Europe/Paris"
                else -> continue
            }
            val before = exposed(field, scope.id, value)
            store.set(scope.id, field.key, value)
            try { assertEquals(scope.id + "/" + field.key, emptySet<String>(), exposed(field,scope.id,value) - before) }
            finally { store.reset(scope.id,field.key) }
        }
    }

    @Test fun conditionalWritesAreAtomicAndMiracastUsesTheSilentCheck() {
        val old = store.scopeRevision("system")
        assertEquals(428,call("PATCH","settings/system").first)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = listOf(false,true).map { value -> pool.submit<Int> { patch("system",mapOf("sleep.enabled" to value),old).first } }.map { it.get() }
            assertEquals(listOf(200,412), results.sorted())
        } finally { pool.shutdownNow() }
        val before = store.scopeRevision("system")
        val pair = mapOf("sleep.start" to "07:05", "sleep.end" to "07:05")
        val error = patch("system", pair).second.getJSONObject("error")
        assertEquals("invalid_settings",error["code"]); assertEquals(pair.keys, (0..1).map { error.getJSONArray("fields").getJSONObject(it)["key"] }.toSet())
        assertEquals(before,store.scopeRevision("system"))
        store.set("system","cast.miracast",false)
        val (status, rejected) = patch("system", mapOf("cast.miracast" to true, "cast.airplay" to true))
        assertEquals(503, status)
        val module = rejected.getJSONObject("error")
        assertEquals("unavailable", module["code"])
        val issue = module.getJSONArray("fields").getJSONObject(0)
        assertEquals("cast.miracast", issue["key"]); assertEquals("module", issue["reason"])
        assertEquals(false,store.get("system","cast.airplay"))
        assertEquals(false,store.get("system","cast.miracast"))
        miracastReady = true
        val allowed = patch("system", mapOf("cast.miracast" to true))
        assertEquals(200, allowed.first)
        assertTrue(fields(allowed.second).single { it["key"] == "cast.miracast" }.has("warn"))
    }

    @Test fun offlineResultsBelongToOneClientAndLocationFollowsTheAppOnly() {
        val androidZone = java.util.TimeZone.getDefault().id
        val result = call("POST","location/search",JSONObject().put("query","Hong" )).second
        assertTrue(result.getBoolean("offline")); val id = result.getJSONArray("items").getJSONObject(0).getString("id")
        val choose = JSONObject().put("placeId",id)
        assertEquals(429,call("POST","location/search",JSONObject().put("query","Hong")).first)
        assertEquals(404,call("POST","location",choose,store.scopeRevision("system"),owner.copy(clientId="other")).first)
        assertEquals(200,call("POST","location",choose,store.scopeRevision("system")).first)
        assertEquals("Asia/Hong_Kong", LocationProvider(store).get().timezone)
        val manual = JSONObject().put("name","Test").put("latitude",35.7).put("longitude",139.7).put("timezone","Asia/Tokyo")
        assertEquals(200,call("POST","location",JSONObject().put("manual",manual),store.scopeRevision("system")).first)
        assertEquals(35.7,LocationProvider(store).get().latitude,0.0)
        assertEquals(200,call("POST","settings/system/reset",JSONObject().put("keys",JSONArray(listOf("location.name"))),store.scopeRevision("system")).first)
        assertEquals("auto",store.get("system","location.mode")); assertEquals(androidZone, java.util.TimeZone.getDefault().id)
        clock += 600_000
        assertEquals(404,call("POST","location",choose,store.scopeRevision("system")).first)
    }

    @Test fun linkPlaceSelectionsAndResetsPublishCompleteLocations() {
        val parts = listOf("mode", "name", "latitude", "longitude", "elevation", "timezone")
        val defaults = parts.map { store.get("system", "location." + it).toString() }
        val changes = mutableListOf<List<String>>()
        store.addListener { scope, keys ->
            if (scope == "system" && keys.any { it.startsWith("location.") }) {
                val snapshot = store.snapshot(scope)
                changes += parts.map { snapshot.getValue("location." + it).toString() }
            }
        }
        val search = call("POST", "location/search", JSONObject().put("query", "Hong"))
        assertEquals(200, search.first)
        val selected = JSONObject().put("placeId", search.second.getJSONArray("items").getJSONObject(0).getString("id"))
        val manual = JSONObject().put("manual", JSONObject().put("name", "Paris").put("latitude", 48.86)
            .put("longitude", 2.35).put("elevation", 35).put("timezone", "Europe/Paris"))
        val placeReset = JSONObject().put("keys", JSONArray(listOf("location.name")))
        fun post(route: String, payload: JSONObject) {
            val before = changes.size
            assertEquals(200, call("POST", route, payload, store.scopeRevision("system")).first)
            assertEquals("one location notification per change", before + 1, changes.size)
        }
        post("location", selected)
        post("location", manual)
        post("settings/system/reset", placeReset)
        post("location", selected)
        post("settings/system/reset", JSONObject())
        assertEquals(listOf("Asia/Hong_Kong", "Europe/Paris", "", "Asia/Hong_Kong", ""), changes.map { it.last() })
        assertEquals(listOf("Hong Kong", "Paris", "", "Hong Kong", ""), changes.map { it[1] })
        assertEquals(listOf(48.86, 2.35, 35.0), changes[1].subList(2, 5).map(String::toDouble))
        assertEquals(changes.first(), changes[3])
        assertEquals(defaults, changes[2])
        assertEquals(defaults, changes.last())
        println("Link place notifications " + JSONArray(changes))
    }
}
