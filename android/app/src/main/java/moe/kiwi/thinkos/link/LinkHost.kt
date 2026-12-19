package moe.kiwi.thinkos.link

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import moe.kiwi.thinkos.BuildConfig
import moe.kiwi.thinkos.net.HttpServer
import moe.kiwi.thinkos.net.LocalNetworkPolicy
import moe.kiwi.thinkos.net.runNetworkTask
import moe.kiwi.thinkos.settings.SettingsStore
import moe.kiwi.thinkos.settings.SystemSettings
import moe.kiwi.thinkos.settings.SystemValues
import moe.kiwi.thinkos.update.UpdateJson
import java.io.File
import java.io.FileNotFoundException

internal class LinkHost(private val app: Context, private val settings: SettingsStore,
                       private val system: SystemValues, private val device: LinkDeviceRuntime,
                       private val deck: moe.kiwi.thinkos.core.DeckLayout, private val safe: () -> Boolean,
                       private val plugins: moe.kiwi.thinkos.plugin.PluginRuntime, private val updates: moe.kiwi.thinkos.update.UpdateRuntime,
                       private val describer: moe.kiwi.thinkos.settings.SettingsDescriber, private val miracastReady: () -> Boolean,
                       private val show: () -> Boolean, private val changed: () -> Unit,
                       private val libraryChanged: (String) -> Unit) {
    data class Window(val name: String, val uri: String, val remainingMs: Long, val pairingId: String?, val code: String?)
    private data class Running(val preferred: Int, val port: Int, val identity: LinkIdentity, val pairing: LinkPairing,
                               val api: LinkApi, val events: LinkEvents, val http: HttpServer)
    private val worker = object : Handler(HandlerThread("ThinkOS-Link").apply { start() }.looper) {
        override fun dispatchMessage(msg: Message) = runNetworkTask("control", ::linkLog) { super.dispatchMessage(msg) }
    }
    private val main = Handler(Looper.getMainLooper())
    private val directory = File(app.noBackupFilesDir, "link")
    private val discovery = LinkDiscovery(app, worker)
    private val accounts by lazy {
        val file = AtomicFile(File(directory, "clients.json"))
        val stored = try { file.openRead().use { input ->
            require(input.channel.size() in 1..65536)
            UpdateJson.read(input.readBytes(), 65536)
        } } catch (missing: FileNotFoundException) { null }
        LinkAccounts(stored, { file.replace(it.toString().toByteArray(Charsets.UTF_8)) }, SystemClock::elapsedRealtime,
            System::currentTimeMillis, Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, 0))
    }
    @Volatile private var running: Running? = null
    private val files by lazy { LinkFilesApi(app, { system.linkReserveBytes }, device, libraryChanged) { event ->
        running?.events?.mediaEvent(event, accounts.clients(null).filter { it.role == "owner" }.mapTo(mutableSetOf()) { it.clientId })
    } }
    private val pluginRevision = java.util.concurrent.atomic.AtomicLong()
    private val installs by lazy { LinkPluginJobs(plugins.companionRegistry, {
        !safe() && updates.environment.value.let { !it.video && !it.casting }
    }, ::ownerEvent) }
    private val apk = LinkApk(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong())
    private fun name(identity: LinkIdentity) = system.castName.ifBlank { "ThinkOS-" + identity.id.takeLast(4).uppercase(java.util.Locale.ROOT) }.linkClip(63)

    fun reconfigure() { worker.post { runCatching { configure() }.onFailure { android.util.Log.w("ThinkOS", "Link unavailable: " + it.javaClass.simpleName) } } }

    private fun stop() {
        val current = running ?: return
        running = null
        try {
            current.events.stop()
        } finally {
            current.http.stop()
            current.pairing.close()
            discovery.set(null)
        }
    }

    private fun configure() {
        if (!system.linkEnabled) { stop(); return }
        if (running?.preferred != system.linkPort) stop()
        if (running == null) {
            val identity = LinkIdentity.load(directory)
            device.storage = files::space
            val events = LinkEvents(SystemClock::elapsedRealtime, device::snapshot, ::linkLog)
            try {
                val places = LinkPlaces(SystemClock::elapsedRealtime, { settings.get(SettingsStore.SYSTEM, SystemSettings.Keys.LOCATION_SEARCH_URL) as String }, { source, locale ->
                    val config = android.content.res.Configuration(app.resources.configuration).apply { setLocale(locale) }
                    app.createConfigurationContext(config).getString(if (source == "timezone") moe.kiwi.thinkos.R.string.form_tz_none else moe.kiwi.thinkos.R.string.form_region_all)
                })
                val preferences = LinkSettingsApi(settings, describer, places, miracastReady)
                events.trackSettings({ synchronized(settings) { settings.scopes().filter { it.hasSettingsPage }.associate { it.id to settings.scopeRevision(it.id) } } },
                    { accounts.clients(null).filter { it.role == "owner" }.mapTo(mutableSetOf()) { it.clientId } })
                val pairing = LinkPairing(identity.id, identity.fingerprint, { name(identity) }, accounts, SystemClock::elapsedRealtime, {
                    events.revoke(it); main.post(changed)
                })
                fun hello() = LinkHello(LinkApi.VERSION.toLong(), LinkApi.VERSION.toLong(), identity.id, name(identity), device.model, apk, Build.VERSION.SDK_INT.toLong(),
                    LinkPairingInfo(pairing.display() != null, listOf("qr", "sas")))
                val management by lazy {
                    val registry = plugins.companionRegistry
                    LinkManagement(plugins, updates, installs, { pluginRevision.get().toString() }, { ids ->
                        LinkBackups(settings, preferences, deck, safe, device.model, moe.kiwi.thinkos.plugin.PluginSchema.API.toLong(), {
                            registry.installed().map { row -> LinkBackupPlugin(row.getValue("id") as String, row.getValue("version") as String,
                                row.getValue("repo") as String, row.getValue("commit") as String) }
                        }, { ids }, registry::available)
                    }) { items, logs ->
                        LinkDiagnosticsReport.make(app, settings, org.json.JSONObject().put("enabled", system.linkEnabled).put("port", running?.port ?: system.linkPort)
                            .put("clients", accounts.clients(null).size), items, plugins.diagnostics(), files.space(), org.json.JSONObject(updates.snapshot()), logs)
                    }
                }
                val api = LinkApi(accounts, pairing, events, ::hello, { device.info(hello()) }, { device.snapshot(events.connected()) },
                    { device.command(it, name(identity)) }, device::art, { worker.post { disableIfEmpty() } }, SystemClock::elapsedRealtime,
                    files::handle, { request, client -> if (request.target == "media.queue") { files.queue(request.args); true } else device.extra(request, client.clientId) }, preferences::handle,
                    { req, route -> management.handle(req, route) }, log = ::linkLog) { request ->
                    val locale = LinkSettingsApi.language(request.headers["accept-language"], java.util.Locale.getDefault())
                    val value = when (request.method) {
                        "GET" -> deck.describe(locale, safe())
                        "PUT", "DELETE" -> deck.modify(request.method, request.headers["if-match"],
                            if (request.method == "PUT") UpdateJson.read(request.body, LinkLimits.jsonBytes) else null, locale, safe())
                        else -> throw LinkFault(404, "not_found")
                    }
                    LinkApi.json(value.toJson()).let { response -> moe.kiwi.thinkos.net.HttpResponse(response.status,
                        response.headers + ("Content-Language" to locale.toLanguageTag()), response.body) }
                }
                val http = HttpServer(LocalNetworkPolicy::privateAddress, api::handle, ::linkLog, threadPrefix = "ThinkOS-Link",
                    listener = identity::listener, portAttempts = 10, requestsPerConnection = LinkLimits.requestsPerConnection,
                    bodyLimit = { method, path -> when {
                        method == "PUT" && CHUNK.matches(path) -> LinkLimits.chunkBytes
                        method == "POST" && path in RESTORE_PATHS -> LinkLimits.backupBytes
                        method == "PATCH" && path.startsWith(LinkApi.PREFIX + "settings/") -> LinkLimits.jsonBytes
                        method in setOf("PUT", "POST") && path.startsWith(LinkApi.PREFIX) -> LinkLimits.jsonBytes
                        else -> 0
                    } }, preflight = { method, path, headers -> if (method == "PUT" && CHUNK.matches(path) || method == "POST" && path in RESTORE_PATHS) try {
                        if (accounts.authorize(headers["authorization"]).role != "owner") throw LinkFault(403, "forbidden")
                        if (headers["x-link-proto"] != LinkApi.VERSION.toString()) throw LinkFault(400, "proto_unsupported")
                        null
                    } catch (fault: LinkFault) { LinkApi.error(fault) } else null },
                    serverName = "ThinkOS-Link/1", reusableBodySize = LinkLimits.chunkBytes, errorResponse = { status ->
                        LinkApi.error(when (status) { 413, 431 -> LinkFault(413, "too_large"); 503 -> LinkFault(503, "busy", 500); 500 -> LinkFault(500, "internal"); else -> LinkFault(400, "bad_request") })
                    })
                val preferred = system.linkPort
                running = Running(preferred, http.start(preferred), identity, pairing, api, events, http)
            } catch (error: Exception) { events.stop(); throw error }
        }
        val current = running ?: return
        discovery.set(LinkDiscovery.Info(current.identity.id, name(current.identity), current.identity.fingerprint.linkHex(), device.model, current.port))
    }

    private fun ownerEvent(payload: org.json.JSONObject) {
        running?.events?.mediaEvent(payload, accounts.clients(null).filter { it.role == "owner" }.mapTo(mutableSetOf()) { it.clientId })
    }
    fun updateChanged() { if (running != null) ownerEvent(LinkUpdateEvent("update").toJson()) }
    fun pluginsChanged() { if (running != null) ownerEvent(LinkPluginsEvent("plugins", pluginRevision.incrementAndGet().toString()).toJson()) }

    fun deckChanged() { worker.post {
        running?.events?.mediaEvent(LinkDeckEvent("deck", deck.tag(safe())).toJson(),
            accounts.clients(null).filter { it.role == "owner" }.mapTo(mutableSetOf()) { it.clientId })
    } }

    private fun setEnabled(value: Boolean) { settings.set(SettingsStore.SYSTEM, SystemSettings.Keys.LINK_ENABLED, value); configure() }
    private fun disableIfEmpty() { if (accounts.clients(null).isEmpty()) setEnabled(false); main.post(changed) }

    fun management(method: String, arg: Any?, reply: (Any?, String?) -> Unit) { worker.post {
        try {
            val value: Any = when (method) {
                "link.clients" -> LinkClients(accounts.clients(null)).toJson().toString()
                "link.setEnabled" -> { setEnabled(arg as Boolean); true }
                "link.remove" -> {
                    val id = arg as String
                    if (running != null) running!!.api.remove(id) else if (!accounts.remove(id)) throw LinkFault(404, "not_found")
                    disableIfEmpty(); true
                }
                "link.openPairing" -> {
                    setEnabled(true)
                    val current = running ?: throw LinkFault(503, "unavailable")
                    current.pairing.open()
                    main.post { if (show()) reply(true, null) else { current.pairing.close(); reply(null, "unavailable") } }
                    return@post
                }
                else -> throw LinkFault(404, "not_found")
            }
            reply(value, null)
        } catch (error: Exception) { reply(null, (error as? LinkFault)?.code ?: "unavailable") }
    } }

    fun window(reply: (Window?) -> Unit) { worker.post {
        val current = running
        val display = current?.pairing?.display()
        val window = if (current == null || display == null) null else {
            val identity = current.identity
            val uri = Uri.Builder().scheme("thinkos-link").authority("pair").appendQueryParameter("v", "1")
                .appendQueryParameter("id", identity.id).appendQueryParameter("a", discovery.addresses(current.port).joinToString(","))
                .appendQueryParameter("fp", LinkSas.encode(identity.fingerprint)).appendQueryParameter("s", display.secret).build().toString()
            Window(name(identity), uri, display.remainingMs, display.pairingId, display.code)
        }
        main.post { reply(window) }
    } }

    fun decide(pairingId: String?, accept: Boolean) { worker.post { runCatching { running?.pairing?.decide(pairingId, accept) } } }
    companion object {
        private val CHUNK = Regex("/link/v1/transfers/[a-f0-9-]{36}")
        private val RESTORE_PATHS = setOf(LinkApi.PREFIX + "restore", LinkApi.PREFIX + "restore/preview")
    }
}

internal fun linkLog(message: String) { android.util.Log.w("ThinkOS", "Link $message") }
