package moe.kiwi.thinkos.plugin

import moe.kiwi.thinkos.core.WallClock
import android.content.Context
import android.os.FileObserver
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import moe.kiwi.thinkos.BuildConfig
import moe.kiwi.thinkos.perf.InputTrace
import moe.kiwi.thinkos.i18n.Formats
import moe.kiwi.thinkos.i18n.Labels
import moe.kiwi.thinkos.i18n.LocaleChain
import moe.kiwi.thinkos.i18n.StringTable
import moe.kiwi.thinkos.i18n.SystemStrings
import moe.kiwi.thinkos.media.MediaEngine
import moe.kiwi.thinkos.media.StoragePermission
import moe.kiwi.thinkos.net.PluginHttp
import moe.kiwi.thinkos.net.PluginDnsResolver
import moe.kiwi.thinkos.settings.SettingError
import moe.kiwi.thinkos.settings.SettingField
import moe.kiwi.thinkos.settings.SettingsDescriber
import moe.kiwi.thinkos.settings.SettingsScope
import moe.kiwi.thinkos.settings.SettingsStore
import moe.kiwi.thinkos.settings.SystemSettings
import moe.kiwi.thinkos.settings.TimezoneSource
import moe.kiwi.thinkos.tz.ZoneFormat
import moe.kiwi.thinkos.tz.ZoneNames
import moe.kiwi.thinkos.tz.Zones
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Lua is confined to PluginThread. Network and durable writes never block that thread. */
class PluginRuntime(
    context: Context, private val callbacks: Callbacks, private val settings: SettingsStore,
    private val media: MediaEngine, storagePermission: StoragePermission,
    private val device: moe.kiwi.thinkos.device.DeviceControl,
    /** `tos.cast.status()`: what the receivers are doing, read when asked. */
    private val castStatus: () -> Map<String, Any?> = { emptyMap() },
) {
    interface Callbacks {
        fun onCatalog(pages: List<PluginPage>, widgets: List<PluginWidget>)
        fun onRegistryChanged() {}
        fun onState(pluginId: String, state: JSONObject)
        fun onFocus(pageKey: String, live: Boolean, release: Boolean, answersTap: Boolean, backFrom: String? = null)
        fun onTileAnimation(pluginId: String, name: String) {}
        fun onError(pluginId: String, message: String)
        /** `tos.panel.close()`: the control sheet's plugin is done. */
        fun onPanelClose() {}
        /** `tos.device.openAndroid(target)`: leave for one of Android's own screens (`wifi` or `settings`). */
        fun onOpenAndroid(target: String) {}
        fun onOpenApp(entry: moe.kiwi.thinkos.apps.AppEntry, result: (Boolean) -> Unit) { result(false) }
        /** `tos.settings.open(scope[, section])`: show a settings page; [scope] is `system` or a plugin id, [section] a category of it. */
        fun onOpenSettings(scope: String, section: String? = null) {}
        /** Native legal notices; restricted to the built-in settings administrator. */
        fun onAbout() {}
        /** Native touch confirmation, never a plugin-supplied approval. */
        fun onPluginConsent(request: RegistryConsent, result: (Boolean) -> Unit) { result(false) }
        /** Main-thread check of the actual visible page. */
        fun registryVisible(id: String): Boolean = false
        fun onboardingStatus(): Map<String, Any?> = mapOf("version" to 1, "active" to false, "updater" to false)
        fun onOpenOnboarding(mode: String) {}
        fun onPractice(pluginId: String, name: String?, text: String) {}
        /** Read-only, immutable update projection. No network on the plugin thread. */
        fun updateStatus(): Map<String, Any?> = emptyMap()
        fun onOpenUpdates(): Boolean = false
        fun layoutConfigured(): Boolean = false
        fun resetLayout() {}
        fun onLinkManagement(method: String, arg: Any?, reply: (Any?, String?) -> Unit) { reply(null, "unavailable") }
        /** Public settings may request a native prompt, never installation approval. */
        fun onEnableMiracast(): Boolean = false
        /** True means the host explains sleep first and turns the schedule on itself if the person agrees. */
        fun onAskSleepSchedule(): Boolean = false
        /** Returns cancellation for the admission task, not an installer/IO handle. */
        fun onUpdateAction(action: String, tapElapsed: Long, result: (Boolean, String?) -> Unit): (() -> Unit)? {
            result(false, "unavailable"); return null
        }
        /** `tos.back.intercept(on)`: the plugin wants to hear Back before the screen leaves its page (ADR-040). */
        fun onBackIntercept(pluginId: String, on: Boolean) {}
        /** The plugin reacted to the `back` event it was sent. */
        fun onBackAnswered(pluginId: String) {}
    }
    private val app = context.applicationContext
    private val thread = HandlerThread("ThinkOS-Plugin").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(4) { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "ThinkOS-PluginIO")
    }
    private val dns = PluginDnsResolver()
    private val astroWorker = Executors.newSingleThreadExecutor { Thread(it, "ThinkOS-Astro") }
    private val storeIO = Executors.newSingleThreadExecutor { Thread(it, "ThinkOS-StoreIO") }
    private val root = File(app.filesDir, "plugins")
    private val dev = File(app.filesDir, "dev-plugins")
    private val active = linkedMapOf<String, Instance>()
    private val pending = linkedMapOf<String, Instance>()
    private val factory = linkedMapOf<String, Bundle>()
    @Volatile private var registryReady = false
    @Volatile private var registryFrame = false
    private val registryPreparing = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var factoryForRegistry = emptyMap<String, Bundle>()
    private val registryWaiters = mutableMapOf<String, Pair<String, (Boolean) -> Unit>>()
    private val registryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val registry by lazy { RegistryRepository(app, settings, object : RegistryRepository.Host {
        override fun prepare(index: PluginFiles.Index, blobs: Map<String, File>, record: JSONObject): File {
            val path = File(root, "${index.id}/${index.version}-${index.digest}").absolutePath
            registryPreparing.add(path)
            return try {
                val bundle = install(index) { file -> blobs.getValue(file).inputStream() }
                RegistryPolicy.manifest(bundle.manifest, JSONObject().put("permissions", record.getJSONArray("confirmed")), record, factoryForRegistry[index.id]?.manifest)
                RegistryPolicy.verifyDirectory(bundle.directory, index.digest)
                bundle.directory
            } catch (error: Exception) { registryPreparing.remove(path); throw error }
        }
        override suspend fun activate(record: JSONObject): Boolean {
            val id = record.getString("id"); val bundled = factoryForRegistry[id]
            if (bundled != null && RegistryPolicy.compare(bundled.version, record.getString("version")) >= 0) {
                registryPreparing.remove(File(root, "$id/${record.getString("version")}-${record.getString("digest")}").absolutePath)
                return true
            }
            val bundle = withContext(Dispatchers.IO) {
                val directory = File(root, "$id/${record.getString("version")}-${record.getString("digest")}")
                val index = RegistryPolicy.verifyDirectory(directory, record.getString("digest"))
                val manifest = readObject(resolve(directory, "manifest.json"))
                RegistryPolicy.manifest(manifest, JSONObject().put("permissions", record.getJSONArray("confirmed")), record, bundled?.manifest)
                require(index.id == id && index.version == record.getString("version"))
                Bundle(directory, manifest, index.digest, registry = true)
            }
            return withTimeout(15_000) { suspendCancellableCoroutine { continuation ->
                worker.post {
                    if (closed || safe) { if (continuation.isActive) continuation.resume(false); return@post }
                    if (active[id]?.bundle?.digest == bundle.digest && active[id]?.disabled != true) { if (continuation.isActive) continuation.resume(true); return@post }
                    registryWaiters[id] = bundle.digest to { result -> if (continuation.isActive) continuation.resume(result) }
                    if (!activate(bundle)) registryWaiters.remove(id)?.second?.invoke(false)
                }
                continuation.invokeOnCancellation { worker.post { registryWaiters.remove(id); pending[id]?.takeIf { it.bundle.digest == bundle.digest }?.let { pending.remove(id); it.terminate(false) } } }
            } }
        }
        override suspend fun remove(id: String) = suspendCancellableCoroutine<Unit> { continuation -> worker.post {
            registryWaiters.remove(id)?.second?.invoke(false)
            pending[id]?.takeIf { it.bundle.registry }?.let { pending.remove(id); it.terminate(false) }
            active[id]?.takeIf { it.bundle.registry }?.let { active.remove(id); it.terminate(true); settings.unregister(id); factory[id]?.let { bundled -> activate(bundled) } }
            publishCatalog(); if (continuation.isActive) continuation.resume(Unit)
        } }
        override suspend fun open(id: String): Boolean = suspendCancellableCoroutine { continuation -> worker.post {
            val instance = active[id]?.takeUnless { it.disabled }; val page = instance?.pages?.firstOrNull { it.app }
            if (page == null) { if (continuation.isActive) continuation.resume(false) }
            else main.post { if (!closed) callbacks.onFocus(page.key, false, false, true); if (continuation.isActive) continuation.resume(!closed) }
        } }
        override suspend fun busy(id: String): Boolean = suspendCancellableCoroutine { continuation -> worker.post {
            val owner = (mediaSnapshot["owner"] as? String).orEmpty().substringBefore(':')
            val mediaBusy = owner == id || devDigests.containsKey(id)
            main.post { if (continuation.isActive) continuation.resume(mediaBusy || callbacks.registryVisible(id)) }
        } }
        override suspend fun consent(value: RegistryConsent): Boolean = suspendCancellableCoroutine { continuation -> main.post {
            if (closed) { if (continuation.isActive) continuation.resume(false) }
            else callbacks.onPluginConsent(value) { accepted -> if (continuation.isActive) continuation.resume(accepted) }
        } }
        override fun changed() { event(null, "plugins"); callbacks.onRegistryChanged() }
        override fun ready() { worker.post { registryReady = true; cleanupVersions() } }
    }) }
    /** Downloaded plugins start only after the first actual frame, one at a time. */
    fun registryAfterFirstFrame() {
        registryFrame = true
        worker.post { if (!safe && !closed && !loading && factoryForRegistry.isNotEmpty()) registry.start() }
    }
    internal fun registryOverrideForTest(roots: moe.kiwi.thinkos.update.UpdateKeys, sources: List<String>) {
        check(BuildConfig.DEBUG); registry.overrideForTest(roots, sources)
    }
    private val stores = mutableMapOf<String, LocalStore>()
    private val devDigests = mutableMapOf<String, String>()
    private val devFiles = mutableMapOf<String, String>()
    private val previousDirectories = mutableMapOf<String, File>()
    private var observer: FileObserver? = null
    private var crashTracker: NativeCrashTracker? = null
    private var loading = false
    private var currentAttention: Array<Any?> = arrayOf("AWAKE")
    @Volatile private var closed = false
    @Volatile private var safe = false
    @Volatile private var diagnosticSnapshot = emptyList<PluginDiagnostic>()
    private val diagnosticCpuNanos = ConcurrentHashMap<String, AtomicLong>()
    /** Immutable copy of every active plugin's translated strings, safe to read from the UI thread. */
    @Volatile private var stringTables = emptyMap<String, StringTable>()
    fun pageTitle(page: PluginPage, locale: Locale): String = page.titleKey?.let { stringTables[page.pluginId]?.format(it, locale) } ?: page.title
    fun text(pluginId: String, key: String): String? = stringTables[pluginId]?.format(key, Locale.getDefault())
    @Volatile private var imageOwners = emptyMap<String, moe.kiwi.thinkos.image.ImageOwner>()
    internal fun imageOwner(pluginId: String) = imageOwners[pluginId]
    /** Immutable per-consumer map of usable aliases to their providers, safe to read from the UI thread. */
    @Volatile private var useAuthorities = emptyMap<String, Map<String, String?>>()
    /** Declared but unusable aliases have no authority. A plugin that never declared the alias owns its own state. */
    internal fun imageAuthority(pluginId: String, alias: String): String? {
        val declared = useAuthorities[pluginId]
        return if (declared == null || alias !in declared) pluginId else declared[alias]
    }
    /** Which permissions each running plugin holds, readable from the UI thread (media controls check it per tap). */
    @Volatile private var permissionSnapshot = emptyMap<String, Set<String>>()
    fun hasPermission(pluginId: String, permission: String): Boolean = permission in permissionSnapshot[pluginId].orEmpty()
    private var mediaSnapshot: Map<String, Any?> = emptyMap()
    private var mediaJson = JSONObject()
    /** Worker-thread copy of each plugin's last published state, so a position tick re-sends only the `media` key. */
    private val published = mutableMapOf<String, JSONObject>()

    /** OS position updates bypass Lua; every interested view receives the same immutable snapshot. */
    fun mediaState(state: Map<String, Any?>) {
        val snapshot = MediaCapability.publicState(state)
        worker.post {
            if (closed || snapshot == mediaSnapshot) return@post
            mediaSnapshot = snapshot
            mediaJson = JsonDocument.fromHost(snapshot) as JSONObject
            active.values.filter { "media" in it.permissions && !it.disabled }.forEach { instance ->
                // Not published yet: the first publication carries the current media state itself.
                val base = published[instance.bundle.id] ?: return@forEach
                val next = JsonDocument.shallowCopy(base).put("media", mediaJson)
                published[instance.bundle.id] = next
                main.post { if (!closed) callbacks.onState(instance.bundle.id, next) }
            }
        }
    }

    /** Media events carry an instance token so callbacks cannot enter a replacement's Lua VM. */
    fun mediaEvent(owner: String, name: String, payload: Map<String, Any?>) {
        worker.post {
            val instance = (active.values + pending.values).firstOrNull { it.mediaOwner == owner && it.mediaLive.get() } ?: return@post
            execute(instance) { it.dispatch(name, arrayOf(payload)) }
        }
    }
    private val refreshDev = Runnable { scanDev() }
    private val systemStrings = SystemStrings(app.resources, app.packageName)
    private val translatedStrings = mutableMapOf<Locale, SystemStrings>()
    private fun systemText(key: String, locale: Locale): String? {
        if (locale == Locale.getDefault()) return systemStrings.get(key)
        val strings = synchronized(translatedStrings) {
            translatedStrings.getOrPut(locale) {
                val configuration = android.content.res.Configuration(app.resources.configuration).apply { setLocale(locale) }
                SystemStrings(app.createConfigurationContext(configuration).resources, app.packageName)
            }
        }
        return strings.get(key)
    }
    private val labels = Labels(
        system = systemStrings::get,
        localizedSystem = ::systemText,
        plugin = { id, key, locale, params ->
            val table = if (Looper.myLooper() == worker.looper) (active[id] ?: pending[id])?.strings else stringTables[id]
            table?.format(key, locale, params)
        },
    )
    internal val describer = SettingsDescriber(settings, labels, automaticText = { scope, key ->
        if (scope == SettingsStore.SYSTEM && key == "cast.name") castStatus()["name"] as? String else null
    }) { scope, locale ->
        if (scope == SettingsStore.SYSTEM) systemText("setting.system.name", locale) ?: "ThinkOS"
        else labels.resolve(scope, settings.scope(scope)?.name ?: scope, locale)
    }
    private val location = moe.kiwi.thinkos.location.LocationProvider(settings)
    private val systemValues = moe.kiwi.thinkos.settings.SystemValues(settings)
    private val astronomy = AstroHost { location.get().toMap() }
    private val mediaCapability = MediaCapability(app, media, storagePermission, io, main)
    private val installedApps = moe.kiwi.thinkos.apps.InstalledApps(app) { event(null, "apps") }
    private val deviceLocale = moe.kiwi.thinkos.device.DeviceLocale(app)
    private val updater = moe.kiwi.thinkos.update.UpdaterClient()
    private val power = moe.kiwi.thinkos.device.PowerClient()
    // A module is activated by a reboot; probe it once per application process.
    // Repeated setup rendering must not block the plugin thread on missing IPC.
    private val setupCapabilities by lazy { registryScope.async { updater.status().getOrNull()?.setup } }

    /** Fixed routing table; handlers only move existing host branches. */
    private val hostCapabilities: Map<String, HostCapability> = linkedMapOf<String, HostCapability>().apply {
        val capability0 = CoreCalls()
        listOf("config", "state.set", "state.get", "data.get", "command.call", "store.get", "store.set", "log", "module").forEach { put(it, capability0) }
        val capability1 = SettingsCalls()
        listOf("settings.list", "settings.get", "settings.set", "settings.setMany", "settings.reset", "settings.open", "settings.about", "settings.layoutConfigured", "settings.resetLayout").forEach { put(it, capability1) }
        val updates = UpdateCalls()
        val companion = LinkCalls()
        listOf("link.clients", "link.setEnabled", "link.openPairing", "link.remove").forEach { put(it, companion) }
        listOf("update.status", "update.open", "update.check", "update.download", "update.install").forEach { put(it, updates) }
        val registryCalls = RegistryCalls()
        listOf("plugins.catalog", "plugins.installed", "plugins.open", "plugins.install", "plugins.update", "plugins.uninstall", "plugins.setAuto").forEach { put(it, registryCalls) }
        val capability2 = DeviceCalls()
        listOf("device.get", "device.mode", "device.setMode", "device.wifi", "device.mute", "device.openAndroid", "device.canSetLocale", "device.setLocale", "device.canSetTimeZone", "device.setTimeZone", "device.canPowerOff", "device.powerOff", "cast.status", "panel.close").forEach { put(it, capability2) }
        val onboarding = OnboardingCalls()
        listOf("onboarding.status", "onboarding.open", "onboarding.practice", "onboarding.stop").forEach { put(it, onboarding) }
        val capability3 = NavigationCalls()
        listOf("back.intercept", "tile.animate", "page.focus", "page.release").forEach { put(it, capability3) }
        val capability4 = TimeCalls()
        listOf("i18n.t", "time.now", "time.format", "tz.home", "tz.info", "tz.zones", "units.get", "units.temperature", "units.wind", "locale").forEach { put(it, capability4) }
        val capability5 = AstroCalls()
        listOf("location.get", "astro.sun", "astro.moon", "astro.seasons").forEach { put(it, capability5) }
        val capability6 = ScheduledCalls()
        listOf("timer.add", "timer.cancel", "sleep").forEach { put(it, capability6) }
        val capability7 = MediaCalls()
        listOf("media.load", "media.play", "media.pause", "media.toggle", "media.next", "media.prev", "media.seek", "media.volume", "media.stop", "media.shuffle", "media.repeat", "media.jump", "media.live", "media.audioTrack", "media.textTrack", "media.probe", "library.list").forEach { put(it, capability7) }
        val capability8 = NetworkCalls()
        listOf("http.get", "http.post", "http.cancel", "net.resolve").forEach { put(it, capability8) }
        val applications = AppsCalls()
        listOf("apps.list", "apps.open").forEach { put(it, applications) }
    }

    /** Settings changed (Server delivery or the device's own settings page): tell the plugin that owns them. */
    private val settingsListener = SettingsStore.Listener { scope, keys ->
        if (scope != SettingsStore.SYSTEM) worker.post { if (!closed) active[scope]?.let(::configChanged) }
        else if (keys.any { it.startsWith("location.") }) {
            event(null, "location", JSONArray())
        }
        if (scope == SettingsStore.SYSTEM && keys.any { it.startsWith("units.") }) event(null, "units", JSONArray())
        if (scope == SettingsStore.SYSTEM && keys.any { it == SystemSettings.Keys.APPS_ANDROID || it == SystemSettings.Keys.APPS_HIDDEN }) event(null, "apps")
    }
    init { settings.addListener(settingsListener) }

    private data class Bundle(
        val directory: File,
        val manifest: JSONObject,
        val digest: String,
        val registry: Boolean = false,
        val views: Map<String, JSONObject> = emptyMap(),
    ) {
        val id: String get() = manifest.getString("id")
        val version: String get() = manifest.getString("version")
    }
    private inner class LocalStore(val id: String) {
        val file = File(app.filesDir, "store/$id.json")
        val document = JsonDocument(loadStore(file))
        var dirty = false
        private val delayed = Runnable { flush() }
        fun set(key: String, value: Any?) {
            require(key.length in 1..128)
            document.set(key, JsonDocument.fromHost(value))
            dirty = true
            worker.removeCallbacks(delayed)
            worker.postDelayed(delayed, 2_000)
        }
        fun flush() {
            worker.removeCallbacks(delayed)
            if (!dirty) return
            val snapshot = document.snapshot()
            dirty = false
            storeIO.execute {
                runCatching {
                    writeAtomic(file, snapshot.toString().toByteArray(Charsets.UTF_8))
                    if (BuildConfig.DEBUG) Log.d(TAG, "[store:$id] persisted coalesced snapshot")
                }
                    .onFailure { error -> worker.post { dirty = true; if (!closed) worker.postDelayed(delayed, 5_000); report(id, Exception("store write failed", error)) } }
            }
        }
    }
    private fun loadStore(file: File): JSONObject = try {
        // AtomicFile.openRead restores .bak after an interrupted fsync/write.
        // Reading the base File directly can parse a partially written document.
        val bytes = AtomicFile(file).openRead().use { it.readBytesLimited(MAX_STATE.toLong()) }
        parseObject(String(bytes, Charsets.UTF_8))
    } catch (_: java.io.FileNotFoundException) {
        JSONObject()
    } catch (error: Exception) {
        report(file.nameWithoutExtension, Exception("store recovery failed", error))
        JSONObject()
    }
    private inner class Instance(val bundle: Bundle, previous: Instance? = null) {
        val permissions = arrayValues(bundle.manifest.optJSONArray("permissions")).map(Any::toString).toSet()
        /** The `system.*` permissions are only ever given to the copy that shipped inside the APK (ADR-035), never to a Git or development copy. */
        fun grantedPermissions(): Set<String> = PluginAuthority.granted(permissions, factory[bundle.id]?.digest == bundle.digest)
        private val appPages = arrayObjects(bundle.manifest.optJSONArray("apps")).map { it.getString("page") }.toSet()
        /** Names this instance's media session; a replacement gets a new token, so late callbacks cannot reach it. */
        val mediaOwner = "${bundle.id}:${NEXT_INSTANCE.incrementAndGet()}"
        val mediaLive = AtomicBoolean(true)
        val imageOwner = moe.kiwi.thinkos.image.ImageOwner(bundle.directory, grantedPermissions())
        val exports = PublicData.exports(bundle.manifest)
        val uses = PublicData.uses(bundle.manifest)
        val calls = PublicData.calls(bundle.manifest)
        val publicCommands = PublicData.publicCommands(bundle.manifest)
        // A restart or upgrade keeps published values and cooldowns, so consumers do not flash empty meanwhile.
        private val predecessor = previous ?: active[bundle.id]
        val exportValues: MutableMap<String, ExportValue> = predecessor?.exportValues ?: linkedMapOf()
        val commandGate: CommandGate = predecessor?.commandGate ?: CommandGate()
        val animationGate: CommandGate = predecessor?.animationGate ?: CommandGate()
        var seenUses = emptyMap<String, UseResolution>()
        val dataPending = mutableSetOf<String>()
        val dataDelivered = mutableMapOf<String, Long>()
        var traceEvent = 0
        var traceStarted = 0L
        var lua: NativeLua? = null
        val state: JsonDocument = previous?.state ?: JsonDocument()
        val strings: StringTable = StringTable.load(bundle.directory)
        /** A manifest string that may be an `@key` reference into this plugin's own tables. */
        fun label(text: String): String = when {
            text.startsWith("@@") -> text.substring(1)
            text.startsWith("@") -> strings.format(text.substring(1), Locale.getDefault()) ?: text.substring(1)
            else -> text
        }
        val scope: SettingsScope? = if (bundle.manifest.has("settings") || bundle.manifest.has("related")) {
            val declared = bundle.manifest.optJSONObject("settings") ?: JSONObject()
            SettingsScope(bundle.id, bundle.manifest.optString("name", bundle.id), linkedMapOf<String, SettingField>().also { fields ->
                declared.keys().forEach { key -> fields[key] = SettingField.parse(key, declared.getJSONObject(key), false, TimezoneSource) }
            }, related = arrayValues(bundle.manifest.optJSONArray("related")).map(Any::toString))
        } else null
        val health: PluginHealth = previous?.health ?: PluginHealth()
        val store = stores.getOrPut(bundle.id) { LocalStore(bundle.id) }
        var publishPending: Runnable? = null
        var publishDueUptime = 0L
        var userEventElapsed: Long? = null
        var lastFastPublishElapsed: Long? = null
        /** While the plugin handles a `back` event: whether it asked the OS for anything but a reading. */
        var backPage: String? = null
        var backAnswered = false
        var updateTapElapsed: Long? = null
        var onboardingTapElapsed: Long? = null
        var error: String? = null
        var disabled = false
        var startTask = 0
        var startupPeak: NativeLua.Step? = null
        var stateTiming: String? = null
        val timers = mutableMapOf<Int, Runnable>()
        val awaits = mutableMapOf<Int, Future<*>?>()
        val httpTasks = mutableMapOf<String, Int>()
        val pages = arrayObjects(bundle.manifest.optJSONArray("pages")).map { page ->
            val viewPath = page.getString("view")
            val view = bundle.views[viewPath] ?: readObject(resolve(bundle.directory, viewPath))
            val variants = page.optJSONArray("variants") ?: view.optJSONArray("variants")
            PluginPage(bundle.id, page.getString("id"), label(page.optString("title", page.getString("id"))), view,
                arrayValues(variants).map { if (it is JSONObject) it.getString("id") else it.toString() },
                if (bundle.registry) emptyList() else arrayValues(page.optJSONArray("roles")).map(Any::toString), page.optInt("priority"), !bundle.registry && page.optBoolean("live"),
                page.optString("title").takeIf { it.startsWith("@") && !it.startsWith("@@") }?.substring(1),
                app = bundle.registry || page.getString("id") in appPages)
        }
        val widgets = arrayObjects(bundle.manifest.optJSONArray("widgets")).map { widget ->
            val alternates = widget.optJSONObject("alternates")
            val viewPath = widget.getString("view")
            PluginWidget(bundle.id, widget.getString("id"), bundle.views[viewPath] ?: readObject(resolve(bundle.directory, viewPath)),
                widget.optString("opens").takeIf(String::isNotBlank),
                alternates?.keys()?.asSequence()?.associateWith { key ->
                    val altPath = alternates.getString(key)
                    bundle.views[altPath] ?: readObject(resolve(bundle.directory, altPath))
                }.orEmpty())
        }
        fun terminate(sendStop: Boolean) {
            updateTapElapsed = null
            mediaLive.set(false)
            main.post { runCatching { media.releaseOwner(mediaOwner) }.onFailure { Log.w(TAG, "Media owner cleanup failed", it) } }
            if (sendStop) runCatching { slice(this) { lua?.dispatch("stop") } }
            publishPending?.let(worker::removeCallbacks)
            publishPending = null
            timers.values.forEach(worker::removeCallbacks)
            timers.clear()
            awaits.values.forEach { it?.cancel(true) }
            awaits.clear()
            httpTasks.clear()
            slice(this) { lua?.close() }
            lua = null
            store.flush()
        }
    }

    fun start(safeMode: Boolean = false) {
        installedApps.start()
        safe = safeMode
        worker.post {
            root.mkdirs()
            dev.mkdirs()
            // The old debug transport is retired; repush source directories with plugin-push.sh.
            dev.listFiles()?.filter { it.isFile && it.extension == "tpk" }?.forEach(File::delete)
            // Recover an interrupted debug directory replacement before catalog discovery.
            dev.listFiles()?.filter { it.name.startsWith(".previous-") }?.forEach { backup ->
                val id = backup.name.removePrefix(".previous-")
                if (id.matches(PLUGIN_ID)) runCatching {
                    val published = File(dev, id)
                    if (published.exists()) PluginFiles.deleteTree(backup)
                    else {
                        require(java.nio.file.Files.isDirectory(backup.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        check(backup.renameTo(published))
                    }
                }.onFailure { report(id, Exception("development directory recovery failed", it)) }
            }
            crashTracker = runCatching { NativeCrashTracker(app) }.getOrElse { report("runtime", it as Exception); null }
            crashTracker?.recoveredPlugin?.let { Log.w(TAG, "Unclean native execution attributed to plugin $it") }
            loading = true
            try {
                val catalog = app.assets.open("plugins/index.json").use {
                    parseObject(String(it.readBytesLimited((256 * 1024).toLong()), Charsets.UTF_8))
                }
                PluginSchema.validateCatalog(catalog)
                val builtins = catalog.getJSONArray("plugins")
                require(builtins.length() <= 32) { "too many bundled plugins" }
                val builtinIds = mutableSetOf<String>()
                // Pipeline install+schema validation with at most 2 background workers so UI/RenderThread never starve on 4-core devices.
                val installGate = java.util.concurrent.Semaphore(2)
                val prepared = arrayObjects(builtins).map { entry ->
                    val id = entry.optString("id", "invalid")
                    try {
                        val index = PluginFiles.parse(entry)
                        require(builtinIds.add(index.id)) { "duplicate bundled plugin id" }
                        id to io.submit<Result<Bundle>> {
                            installGate.acquire()
                            try { runCatching { install(index) { path -> app.assets.open("plugins/${index.id}/$path") } } }
                            finally { installGate.release() }
                        }
                    } catch (e: Exception) {
                        report(id, e)
                        null
                    }
                }
                prepared.forEach { item ->
                    if (item == null) return@forEach
                    val (id, future) = item
                    try {
                        val bundle = future.get().getOrThrow()
                        factory[bundle.id] = bundle
                        if (!safe || bundle.id == "clock") activate(bundle)
                    } catch (e: Exception) { report(id, e) }
                }
                loading = false
                factoryForRegistry = factory.toMap()
                if (registryFrame && !safe) registry.start()
                persistInstalled(); cleanupVersions()
                publishCatalog()
                if (BuildConfig.DEBUG && !safe) {
                    @Suppress("DEPRECATION")
                    val watcher = object : FileObserver(dev.absolutePath, MOVED_TO or DELETE) {
                        override fun onEvent(event: Int, path: String?) {
                            if (path != null && !path.startsWith(".") && !closed) {
                                worker.removeCallbacks(refreshDev)
                                worker.postDelayed(refreshDev, 150)
                            }
                        }
                    }
                    observer = watcher
                    watcher.startWatching()
                    scanDev()
                }
            } catch (e: Exception) { loading = false; report("runtime", e); publishCatalog() }
        }
    }
    /** When each plugin's own page was last tapped, so a page change it asks for in reply is allowed through. */
    private val tapped = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun event(pluginId: String?, name: String, args: JSONArray = JSONArray()) {
        val eventElapsed = SystemClock.elapsedRealtime()
        if (pluginId != null && name == "tap") tapped[pluginId] = SystemClock.elapsedRealtime()
        val values = (JsonDocument.toHost(args) as List<*>).toTypedArray()
        val traceEvent = InputTrace.enqueue(pluginId, name)
        worker.post {
            InputTrace.workerStart(traceEvent)
            if (pluginId == null && name == "attention") currentAttention = values
            val targets = if (pluginId == null) active.values.toList() else listOfNotNull(active[pluginId])
            targets.forEach { instance ->
                if (name == "mode" && instance.bundle.manifest.getInt("api") < 10) return@forEach
                if (pluginId != null && PluginUpdatePolicy.userEvent(name, values)) instance.updateTapElapsed = eventElapsed
                if (pluginId != null && (name == "tap" || name == "form.change")) instance.onboardingTapElapsed = eventElapsed
                if (name in PluginEventPolicy.restricted && !PluginEventPolicy.allows(
                        name, instance.bundle.manifest.getInt("api"), instance.grantedPermissions())) return@forEach
                if (pluginId != null && PublishPolicy.isUserEvent(name)) noteUserEvent(instance, eventElapsed)
                if (traceEvent != 0) {
                    instance.traceEvent = traceEvent
                    instance.traceStarted = InputTrace.publishing()
                }
                if (name != "back") {
                    InputTrace.marked(InputTrace.LUA, traceEvent) { execute(instance) { it.dispatch(name, values) } }
                    return@forEach
                }
                // Back (ADR-040): did the plugin do anything about it? If not, the next press leaves without it.
                instance.backPage = (values.firstOrNull() as? String)?.let { instance.bundle.id + "." + it }
                instance.backAnswered = false
                try {
                    InputTrace.marked(InputTrace.LUA, traceEvent) { execute(instance) { it.dispatch(name, values) } }
                } finally { instance.backPage = null }
                if (instance.backAnswered) main.post { if (!closed) callbacks.onBackAnswered(instance.bundle.id) }
            }
            if (pluginId == null && name == "attention" &&
                (values.firstOrNull() as? String)?.equals("ASLEEP", ignoreCase = true) == true) {
                active.values.forEach { it.lua?.compact() }
            }
        }
    }
    fun setVariant(pluginId: String, variant: String) {
        val elapsed = SystemClock.elapsedRealtime()
        worker.post {
            active[pluginId]?.let {
                noteUserEvent(it, elapsed)
                it.state.set("variant", variant)
                publishState(it)
            }
        }
    }
    internal val companionRegistry get() = registry

    internal suspend fun companionItems(locale: Locale): List<moe.kiwi.thinkos.link.LinkPluginItem> = withTimeout(5_000L) {
        suspendCancellableCoroutine { reply ->
            if (!worker.post {
                if (reply.isActive) reply.resumeWith(runCatching {
                    val records = registry.installed(locale).associateBy { it.getValue("id") as String }
                    (factory.keys + active.keys + records.keys).sorted().map { id ->
                        val record = records[id]
                        val bundle = active[id]?.bundle ?: factory[id]
                        val source = when { record != null -> "registry"; bundle == factory[id] -> "builtin"; else -> "local" }
                        val title = bundle?.manifest?.optString("name", id) ?: id
                        val name = if (title.startsWith("@")) active[id]?.strings?.format(title.removePrefix("@"), locale) ?: id else title
                        val available = (record?.get("available_version") as? String)?.takeIf { record["update"] == true }
                        val pages = arrayObjects(bundle?.manifest?.optJSONArray("pages")).map { id + "." + it.getString("id") }
                        moe.kiwi.thinkos.link.LinkPluginItem(id, record?.get("name") as? String ?: name,
                            record?.get("version") as? String ?: requireNotNull(bundle).version, source, record != null, record?.get("auto") as? Boolean,
                            pages, if (record == null) arrayValues(bundle?.manifest?.optJSONArray("permissions")).map(Any::toString) else registry.confirmed(id),
                            available?.let { moe.kiwi.thinkos.link.LinkPluginVersion(it) })
                    }
                })
            }) reply.cancel()
        }
    }

    fun diagnostics(): List<PluginDiagnostic> = diagnosticSnapshot
    /** Debug receiver only: cumulative worker CPU, including host calls, without private plugin state. */
    fun debugCpuNanos(): Map<String, Long> = if (BuildConfig.DEBUG) diagnosticCpuNanos.mapValues { it.value.get() } else emptyMap()
    /** Debug-only failure exercise. Restarting the process restores the normal catalog. */
    fun debugDisableAll() {
        if (!BuildConfig.DEBUG) return
        worker.post {
            pending.values.toList().forEach { it.terminate(false) }
            pending.clear()
            active.values.toList().forEach { it.terminate(true); it.disabled = true }
            publishCatalog()
            Log.i(TAG, "DEBUG plugins_disabled count=${active.size} lua=${active.values.sumOf { it.lua?.bytes() ?: 0 }}")
        }
    }
    /** Language, 12/24-hour setting or time zone changed: tell every plugin so it can recompute its text. */
    fun localeChanged() { Formats.invalidate(); event(null, "locale", JSONArray()) }
    fun restoreFactory() {
        registry.restoreFactory()
        worker.post {
            dev.listFiles()?.forEach(PluginFiles::deleteTree)
            devDigests.clear(); devFiles.clear(); previousDirectories.clear()
            crashTracker?.reset()
            pending.values.toList().forEach { it.terminate(false) }; pending.clear()
            active.values.toList().forEach { it.terminate(true); settings.unregister(it.bundle.id) }; active.clear()
            factory.values.filter { !safe || it.id == "clock" }.forEach { activate(it) }
            publishCatalog()
        }
    }
    fun close() {
        closed = true
        registry.close(); registryScope.cancel()
        installedApps.close()
        imageOwners = emptyMap()
        settings.removeListener(settingsListener)
        observer?.stopWatching()
        worker.post {
            pending.values.toList().forEach { it.terminate(false) }; pending.clear()
            active.values.toList().forEach { it.terminate(true) }; active.clear()
            stores.values.forEach { it.flush() }
            dns.close()
            PluginHttp.onNetworkChanged()
            io.shutdownNow()
            astroWorker.shutdownNow()
            storeIO.shutdown()
            crashTracker?.close()
            worker.removeCallbacksAndMessages(null)
            thread.quitSafely()
        }
    }
    private fun owned(instance: Instance) = !closed && (active[instance.bundle.id] === instance || pending[instance.bundle.id] === instance)
    private inline fun <T> slice(instance: Instance, body: () -> T): T {
        val began = if (BuildConfig.DEBUG) Debug.threadCpuTimeNanos() else 0L
        crashTracker?.enter(instance.bundle.id, instance.bundle.digest)
        return try { body() } finally {
            crashTracker?.clear()
            instance.stateTiming?.let { Log.d(TAG, "[plugin:${instance.bundle.id}] state.set $it") }
            instance.stateTiming = null
            if (BuildConfig.DEBUG) diagnosticCpuNanos.getOrPut(instance.bundle.id) { AtomicLong() }
                .addAndGet((Debug.threadCpuTimeNanos() - began).coerceAtLeast(0))
        }
    }
    private fun activate(bundle: Bundle, previous: Instance? = null): Boolean {
        pending.remove(bundle.id)?.terminate(false)
        var candidate: Instance? = null
        try {
            val instance = Instance(bundle, previous)
            candidate = instance
            registerScope(instance)
            if (crashTracker?.blocked(bundle.id, bundle.digest) == true) {
                instance.disabled = true
                instance.error = "Quarantined after repeated unclean native exits; retry in one hour"
                if (active[bundle.id] == null) active[bundle.id] = instance
                worker.postDelayed({ if (active[bundle.id] === instance && !closed) activate(bundle, instance) }, PluginHealth.HOUR)
                publishCatalog()
                return false
            }
            pending[bundle.id] = instance
            if (!instance.state.value.has("variant")) instance.pages.firstOrNull()?.variants?.firstOrNull()?.let { instance.state.set("variant", it) }
            if (bundle.manifest.has("main")) {
                val lua = slice(instance) { NativeLua { method, args, taskId -> host(instance, method, args, taskId) } }
                instance.lua = lua
                slice(instance) { lua.run(LuaBootstrap.code, "@runtime/bootstrap") }
                slice(instance) { lua.bindEntries() }
                slice(instance) { lua.run(resolve(bundle.directory, bundle.manifest.getString("main")).readText(), "@${bundle.id}/main.lua") }
                val step = slice(instance) { lua.dispatch("start") }
                instance.startTask = step.taskId
                handleStep(instance, step, startup = true)
            } else commit(instance)
            return active[bundle.id] === instance || pending[bundle.id] === instance
        } catch (error: Exception) {
            candidate?.let { failCandidate(it, error) } ?: report(bundle.id, error)
            return false
        }
    }
    private fun commit(instance: Instance) {
        persistInstalled(instance)
        pending.remove(instance.bundle.id)
        instance.startTask = 0
        val previous = active.put(instance.bundle.id, instance)
        if (previous != null && previous.bundle.directory != instance.bundle.directory) previousDirectories[instance.bundle.id] = previous.bundle.directory
        previous?.terminate(true)
        registryPreparing.remove(instance.bundle.directory.absolutePath)
        registryWaiters[instance.bundle.id]?.takeIf { it.first == instance.bundle.digest }?.let { registryWaiters.remove(instance.bundle.id); it.second(true) }
        if (instance.exports.isNotEmpty() || instance.exportValues.isNotEmpty()) captureExports(instance, instance.state.snapshot())
        // A plugin installed/replaced while already asleep must learn that state before
        // its deferred work starts, even when the sensors have no new transition to emit.
        worker.post {
            if (active[instance.bundle.id] === instance) execute(instance) { it.dispatch("attention", currentAttention) }
        }
        publishCatalog()
        publishState(instance)
        cleanupVersions()
        // Reclaim startup AST/parse/JSON temporaries once the plugin has committed.
        instance.lua?.compact()
        val timing = instance.startupPeak?.let { "; start ${it.timing()}" }.orEmpty()
        Log.i(TAG, "[plugin:${instance.bundle.id}] loaded ${instance.bundle.version}; Lua ${instance.lua?.bytes() ?: 0} bytes$timing")
    }
    /** A plugin's declared settings exist from the moment its code starts, so `tos.config` is right in `start`. */
    private fun registerScope(instance: Instance) {
        instance.scope?.let(settings::register) ?: settings.unregister(instance.bundle.id)
    }
    private fun failCandidate(instance: Instance, error: Exception) {
        registryPreparing.remove(instance.bundle.directory.absolutePath)
        registryWaiters[instance.bundle.id]?.takeIf { it.first == instance.bundle.digest }?.let { registryWaiters.remove(instance.bundle.id); it.second(false) }
        if (pending[instance.bundle.id] === instance) pending.remove(instance.bundle.id)
        // The old version keeps running with its own declarations.
        active[instance.bundle.id]?.let(::registerScope) ?: settings.unregister(instance.bundle.id)
        instance.terminate(false)
        report(instance.bundle.id, error)
        val old = active[instance.bundle.id]
        if (old == null || old.lua == null) {
            val retained = old ?: instance.also { active[instance.bundle.id] = it }
            retained.error = error.message
            recover(retained, true)
        } else if (factory[instance.bundle.id]?.directory != instance.bundle.directory && old.bundle.directory != instance.bundle.directory) instance.bundle.directory.deleteRecursively()
    }
    private fun execute(instance: Instance, call: (NativeLua) -> NativeLua.Step) {
        if (!owned(instance) || instance.disabled) return
        val lua = instance.lua ?: return
        try { handleStep(instance, slice(instance) { call(lua) }) }
        catch (error: Exception) { instance.error = error.message; report(instance.bundle.id, error); recover(instance, true) }
    }
    private fun handleStep(instance: Instance, step: NativeLua.Step, startup: Boolean = false) {
        if (startup && step.cpuMicros > (instance.startupPeak?.cpuMicros ?: -1)) instance.startupPeak = step
        if (step.status != NativeLua.WAITING) instance.awaits.remove(step.taskId)?.cancel(false)
        if (step.failed) {
            val failure = LuaFailure(step, if (startup) "start" else "event")
            if (startup) failCandidate(instance, failure)
            else {
                instance.error = step.message
                report(instance.bundle.id, failure)
                recover(instance, step.resourceFailure)
            }
        } else if (startup && step.status == NativeLua.DONE) commit(instance)
    }
    private fun recover(instance: Instance, resource: Boolean) {
        val action = instance.health.failure(SystemClock.elapsedRealtime(), resource)
        if (action != PluginHealth.Action.KEEP) {
            if (instance.bundle.registry && registry.isTrial(instance.bundle.id, instance.bundle.digest)) {
                instance.terminate(false); instance.disabled = true
                registry.failed(instance.bundle.id, instance.bundle.digest)
                publishCatalog(); return
            }
            instance.terminate(false)
            instance.disabled = action == PluginHealth.Action.COOL_DOWN
            val delay = (instance.health.retryAt - SystemClock.elapsedRealtime()).coerceAtLeast(1)
            worker.postDelayed({
                if (active[instance.bundle.id] === instance && !closed) {
                    if (instance.disabled) instance.health.cooledDown()
                    activate(instance.bundle, instance)
                }
            }, delay)
        }
        if (action == PluginHealth.Action.KEEP) updateDiagnostics() else publishCatalog()
    }
    private fun resume(instance: Instance, taskId: Int, values: Array<Any?>) {
        if (!owned(instance) || instance.lua == null || instance.disabled || !instance.awaits.containsKey(taskId)) return
        instance.awaits.remove(taskId)
        instance.httpTasks.entries.removeAll { it.value == taskId }
        val startup = pending[instance.bundle.id] === instance && instance.startTask == taskId
        try {
            val step = slice(instance) { instance.lua!!.resume(taskId, values) }
            handleStep(instance, step, startup)
        } catch (error: Exception) {
            if (startup) failCandidate(instance, error)
            else {
                instance.error = error.message
                report(instance.bundle.id, error)
                recover(instance, true)
            }
        }
    }
    private fun host(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
        if (instance.backPage != null && method !in QUIET_METHODS) instance.backAnswered = true
        val capability = hostCapabilities[method] ?: error("Unavailable API: $method")
        return capability.call(instance, method, args, taskId)
    }

    private fun interface HostCapability {
        fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any?
    }

    private inner class CoreCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            fun arg(index: Int) = args.getOrNull(index)
            fun number(index: Int) = (arg(index) as Number).toDouble()
            return when (method) {
                "config" -> LinkedHashMap(settings.snapshot(bundle.id))
                "state.set" -> {
                    val trace = BuildConfig.DEBUG && (arg(0) as? String)?.let { it.length >= 16 * 1024 } == true
                    val began = if (trace) Debug.threadCpuTimeNanos() else 0
                    val collections = if (trace) Debug.getRuntimeStat("art.gc.blocking-gc-count") else null
                    val patch = statePatch(arg(0), reserveUses = bundle.manifest.getInt("api") >= 6)
                    val parsed = if (trace) Debug.threadCpuTimeNanos() else 0
                    instance.state.merge(patch, owned = true)
                    val merged = if (trace) Debug.threadCpuTimeNanos() else 0
                    publishState(instance)
                    if (trace) {
                        val done = Debug.threadCpuTimeNanos()
                        instance.stateTiming = "chars=${(arg(0) as String).length} parse=${(parsed - began) / 1000}us merge=${(merged - parsed) / 1000}us publish=${(done - merged) / 1000}us gc=$collections->${Debug.getRuntimeStat("art.gc.blocking-gc-count")}"
                    }
                    null
                }
                "state.get" -> {
                    val requested = arg(0) as? String ?: ""
                    if (requested == "media" || requested.startsWith("media.")) {
                        require("media" in instance.permissions) { "media permission required" }
                        JsonDocument.toHost(path(mediaJson, requested.removePrefix("media").removePrefix(".")))
                    } else JsonDocument.toHost(path(instance.state.value, requested))
                }
                "data.get" -> readUse(instance, arg(0) as String)
                "command.call" -> callCommand(instance, arg(0) as String, arg(1))
                "store.get" -> JsonDocument.toHost(instance.store.document.value.opt(arg(0) as String))
                "store.set" -> { instance.store.set(arg(0) as String, arg(1)); null }
                "log" -> {
                    val level = when (arg(0)) { "error" -> Log.ERROR; "warn" -> Log.WARN; else -> Log.INFO }
                    Log.println(level, TAG, "[plugin:${bundle.id}] ${(arg(1) as? String).orEmpty().take(4096)}")
                    null
                }
                "module" -> {
                    val name = arg(0) as String
                    require(name.length <= 128 && name.matches(MODULE_NAME) && !name.contains(".."))
                    val module = resolve(bundle.directory, name.replace('.', '/') + ".lua")
                    require(module.isFile && module.length() <= MAX_STATE)
                    module.readText()
                }
                else -> error("Unavailable API: $method")
            }
        }
    }

    private inner class SettingsCalls : HostCapability {
        private fun beforeWrite(scope: String, values: Map<String, Any>) {
            if (SystemSettings.needsMiracastCheck(settings, scope, values) && !callbacks.onEnableMiracast())
                throw SettingError("feature_pending", message = app.getString(moe.kiwi.thinkos.R.string.feature_module_checking))
            // Refused without a message: the native screen that follows says everything.
            if (scope == SettingsStore.SYSTEM && moe.kiwi.thinkos.core.SleepIntro.beforeSchedule(values[SystemSettings.Keys.SLEEP_ENABLED],
                    settings.get(scope, SystemSettings.Keys.SLEEP_ENABLED), settings.get(scope, SystemSettings.Keys.SLEEP_INTRO_SEEN) == true) &&
                callbacks.onAskSleepSchedule())
                throw SettingError("confirm_pending", message = "")
        }
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            fun arg(index: Int) = args.getOrNull(index)
            fun number(index: Int) = (arg(index) as Number).toDouble()
            return when (method) {
                "settings.layoutConfigured", "settings.resetLayout" -> {
                    requireSettingsAdmin(instance)
                    require(bundle.manifest.getInt("api") >= 15 && args.isEmpty())
                    if (method == "settings.layoutConfigured") callbacks.layoutConfigured()
                    else if (!PluginUpdatePolicy.fresh(instance.updateTapElapsed, SystemClock.elapsedRealtime(), TAP_ANSWER_MILLIS)) "tap"
                    else { callbacks.resetLayout(); true }
                }
                "settings.list" -> { requireSettingsAdmin(instance); describer.list(Locale.getDefault()) }
                "settings.get" -> { requireSettingsAdmin(instance); describer.describe(arg(0) as String, Locale.getDefault()) }
                "settings.set" -> {
                    requireSettingsAdmin(instance)
                    try {
                        mapOf("value" to settings.set(arg(0) as String, arg(1) as String, arg(2)) { beforeWrite(arg(0) as String, it) })
                    } catch (error: SettingError) {
                        // An ordering error names the other setting; hand over its label, not its key.
                        val args = LinkedHashMap(error.args)
                        (args["key"] as? String)?.let { other ->
                            settings.scope(arg(0) as String)?.fields?.get(other)?.let { args["label"] = labels.resolve(arg(0) as String, it.label, Locale.getDefault()) }
                        }
                        mapOf("error" to mapOf("code" to error.code, "args" to args, "message" to error.message))
                    }
                }
                "settings.setMany" -> {
                    requireSettingsAdmin(instance)
                    val values = (arg(1) as? Map<*, *>)?.entries?.associate { (key, value) ->
                        require(key is String) { "setting key must be text" }
                        key to value
                    } ?: error("settings values must be a table")
                    try {
                        mapOf("value" to settings.setMany(arg(0) as String, values) { beforeWrite(arg(0) as String, it) })
                    } catch (error: SettingError) {
                        mapOf("error" to mapOf("code" to error.code, "args" to error.args, "message" to error.message))
                    }
                }
                "settings.reset" -> {
                    requireSettingsAdmin(instance)
                    try {
                        settings.reset(arg(0) as String, arg(1) as? String) { beforeWrite(arg(0) as String, it) }
                        null
                    } catch (error: SettingError) {
                        mapOf("error" to mapOf("code" to error.code, "args" to error.args, "message" to error.message))
                    }
                }
                "settings.open" -> {
                    // Showing a settings page is what a tap on the plugin's own button asks for, never something it does on its own.
                    val scope = arg(0) as? String ?: error("settings scope required")
                    require(SystemClock.elapsedRealtime() - (tapped[bundle.id] ?: Long.MIN_VALUE / 2) < TAP_ANSWER_MILLIS) { "settings.open answers a tap" }
                    require(scope == SettingsStore.SYSTEM || settings.scope(scope) != null) { "unknown settings scope" }
                    val section = arg(1)?.let { it as? String ?: error("settings section must be text") }
                    require(section == null || section.matches(SETTINGS_SECTION)) { "unknown settings section" }
                    main.post { if (!closed) callbacks.onOpenSettings(scope, section) }
                    null
                }
                "settings.about" -> {
                    require(bundle.manifest.getInt("api") >= 9) { "settings.about requires API 9" }
                    requireSettingsAdmin(instance)
                    main.post { if (!closed) callbacks.onAbout() }
                    null
                }
                else -> error("Unavailable API: $method")
            }
        }
    }

    private inner class RegistryCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            require(instance.bundle.manifest.getInt("api") >= 10) { "plugins requires API 10" }
            requireSystem(instance, "system.plugins")
            if (method == "plugins.installed") {
                require(args.isEmpty())
                return registry.installed()
            }
            if (method != "plugins.catalog") require(PluginUpdatePolicy.fresh(instance.updateTapElapsed, SystemClock.elapsedRealtime(), TAP_ANSWER_MILLIS)) { "plugins operation answers a tap" }
            val id = if (method == "plugins.catalog") null else (args.getOrNull(0) as? String)?.takeIf { it.matches(Regex("[a-z][a-z0-9-]{0,63}")) } ?: error("Invalid plugin ID")
            if (method == "plugins.setAuto") {
                require(args.size == 2 && args[1] is Boolean)
                return if (registry.setAuto(id!!, args[1] as Boolean)) mapOf("value" to true) else mapOf("error" to "not-installed")
            }
            require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
            val options = if (method == "plugins.catalog") (args.getOrNull(0) as? Map<*, *>) ?: emptyMap<Any, Any>() else emptyMap<Any, Any>()
            val task = CapabilityAwait({ !closed && instance.mediaLive.get() }) { values -> worker.post { resume(instance, taskId, values) } }
            instance.awaits[taskId] = task
            val job = registryScope.launch {
                try {
                    val result = if (method == "plugins.catalog") registry.catalog(options) else registry.mutate(method.substringAfter('.'), id!!)
                    task.finish(result)
                } catch (_: kotlinx.coroutines.CancellationException) { task.cancel(true) }
                catch (error: Exception) { task.finish(null, (error.message ?: "unavailable").take(160)) }
            }
            task.onCancel { job.cancel() }
            return null
        }
    }

    private inner class LinkCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            require(instance.bundle.manifest.getInt("api") >= 13) { "link requires API 13" }
            requireSystem(instance, "system.link")
            val arg = when (method) {
                "link.setEnabled" -> args.single() as Boolean
                "link.remove" -> (args.single() as String).also { require(it.length == 36) }
                else -> { require(args.isEmpty()); null }
            }
            require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
            val tap = instance.updateTapElapsed
            val job = CapabilityAwait({ !closed && instance.mediaLive.get() }) { values -> worker.post { resume(instance, taskId, values) } }
            instance.awaits[taskId] = job
            main.post {
                if (!job.live()) return@post
                if (method != "link.clients" && !PluginUpdatePolicy.fresh(tap, SystemClock.elapsedRealtime(), TAP_ANSWER_MILLIS)) job.finish(null, "tap")
                else callbacks.onLinkManagement(method, arg) { value, error -> job.finish(value, error) }
            }
            return null
        }
    }

    private inner class UpdateCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            PluginUpdatePolicy.requireRead(bundle.manifest.getInt("api"), instance.permissions,
                factory[bundle.id]?.digest == bundle.digest)
            require(args.isEmpty()) { "update methods take no arguments" }
            if (method == "update.status") return callbacks.updateStatus()
            require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
            val tap = instance.updateTapElapsed
            val job = CapabilityAwait({ !closed && instance.mediaLive.get() }) { values -> worker.post { resume(instance, taskId, values) } }
            instance.awaits[taskId] = job
            main.post {
                if (!job.live()) return@post
                if (!PluginUpdatePolicy.fresh(tap, SystemClock.elapsedRealtime(), systemValues.updateManualMillis)) {
                    job.finish(null, "tap"); return@post
                }
                try {
                    if (method == "update.open") {
                        val opened = callbacks.onOpenUpdates()
                        job.finish(if (opened) true else null, if (opened) null else "unavailable")
                    } else {
                        val cancel = callbacks.onUpdateAction(method.removePrefix("update."), tap!!) { accepted, error ->
                            job.finish(if (accepted) true else null, error)
                        }
                        if (cancel != null) job.onCancel(cancel)
                    }
                } catch (_: Exception) { job.finish(null, "unavailable") }
            }
            return null
        }
    }

    private inner class OnboardingCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            require(instance.bundle.manifest.getInt("api") >= 10) { "onboarding requires API 10" }
            requireSettingsAdmin(instance)
            if (method == "onboarding.status") {
                require(args.isEmpty())
                return callbacks.onboardingStatus()
            }
            if (method == "onboarding.practice" || method == "onboarding.stop") {
                require(args.size == if (method == "onboarding.stop") 0 else 2) { "invalid practice arguments" }
                require(instance.pages.any { "onboarding" in it.roles }) { "onboarding role required" }
                val name = if (method == "onboarding.stop") null else args.getOrNull(0) as? String
                require(method == "onboarding.stop" || name in setOf("swipe", "variant", "panel", "back", "home", "long-press")) {
                    "unknown practice"
                }
                val text = if (name == null) "" else args.getOrNull(1) as? String ?: ""
                require(text.length <= 200) { "practice text too long" }
                main.post { if (!closed) callbacks.onPractice(instance.bundle.id, name, text) }
                return true
            }
            require(args.size == 1) { "onboarding.open needs one mode" }
            val mode = args[0] as? String ?: error("onboarding mode must be text")
            require(mode in setOf("restart", "resume")) { "unknown onboarding mode" }
            require(PluginUpdatePolicy.fresh(instance.onboardingTapElapsed, SystemClock.elapsedRealtime(), TAP_ANSWER_MILLIS)) {
                "onboarding.open answers a tap"
            }
            main.post { if (!closed) callbacks.onOpenOnboarding(mode) }
            return true
        }
    }

    private inner class DeviceCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            fun arg(index: Int) = args.getOrNull(index)
            fun number(index: Int) = (arg(index) as Number).toDouble()
            return when (method) {
                "device.get" -> { requireSystem(instance, "system.device"); device.snapshot() }
                "device.mode" -> {
                    require(args.isEmpty()) { "device.mode needs no arguments" }
                    DeviceModePolicy.requireRead(bundle.manifest.getInt("api"))
                    device.currentMode()
                }
                "device.setMode" -> {
                    require(args.size == 1) { "device.setMode needs one mode" }
                    val value = arg(0) as? String ?: error("device mode must be text")
                    val tap = instance.onboardingTapElapsed
                    val api = bundle.manifest.getInt("api")
                    val permissions = instance.permissions.toSet()
                    val isFactory = factory[bundle.id]?.digest == bundle.digest
                    fun authorize() = DeviceModePolicy.requireWrite(api, permissions, isFactory, value, tap, SystemClock.elapsedRealtime())
                    DeviceModePolicy.requireRead(api)
                    require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
                    val task = CapabilityAwait({ !closed && instance.mediaLive.get() }) { values -> worker.post { resume(instance, taskId, values) } }
                    instance.awaits[taskId] = task
                    main.post {
                        if (task.live()) {
                            try {
                                authorize()
                                if (device.setMode(value)) task.finish(true) else task.finish(null, "unavailable")
                            } catch (error: Exception) { task.finish(null, error.message ?: "unavailable") }
                        }
                    }
                    null
                }
                "device.wifi" -> { requireSystem(instance, "system.device"); device.setWifi(arg(0) == true); null }
                "device.mute" -> { requireSystem(instance, "system.device"); device.setMuted(arg(0) == true); null }
                "device.openAndroid" -> {
                    requireSystem(instance, "system.device")
                    val target = arg(0) as? String ?: error("Android screen must be text")
                    require(target in setOf("wifi", "settings", "locale", "date", "accessibility")) { "unknown Android screen" }
                    require(target in setOf("wifi", "settings") || bundle.manifest.getInt("api") >= 10) { "Android screen requires API 10" }
                    main.post { if (!closed) callbacks.onOpenAndroid(target) }
                    null
                }
                "device.canSetLocale", "device.canSetTimeZone", "device.setLocale", "device.setTimeZone" -> {
                    requireSystem(instance, "system.device")
                    require(bundle.manifest.getInt("api") >= 10) { "device setup requires API 10" }
                    val mutating = method == "device.setLocale" || method == "device.setTimeZone"
                    require(args.size == if (mutating) 1 else 0)
                    val value = if (mutating) arg(0) as? String ?: error("setup value must be text") else ""
                    require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
                    val tap = instance.onboardingTapElapsed
                    val task = CapabilityAwait({ !closed && instance.mediaLive.get() }) { values -> worker.post { resume(instance, taskId, values) } }
                    instance.awaits[taskId] = task
                    val job = registryScope.launch {
                        try {
                            val capabilities = setupCapabilities.await()
                            fun fresh() = PluginUpdatePolicy.fresh(tap, SystemClock.elapsedRealtime(), TAP_ANSWER_MILLIS)
                            val supported = android.os.Build.VERSION.SDK_INT == 27
                            val result = when (method) {
                                "device.canSetLocale" -> deviceLocale.available() || supported && capabilities?.language == true
                                "device.canSetTimeZone" -> supported && capabilities?.timezone == true
                                "device.setLocale" -> {
                                    if (!fresh()) false
                                    else {
                                        val granted = deviceLocale.available() || supported && capabilities?.language == true &&
                                            updater.grantLanguage(tap!!).isSuccess
                                        granted && fresh() && deviceLocale.set(value)
                                    }
                                }
                                else -> supported && capabilities?.timezone == true && fresh() &&
                                    moe.kiwi.thinkos.device.SystemTimeZone.set(updater, value, tap!!)
                            }
                            task.finish(result)
                        } catch (_: kotlinx.coroutines.CancellationException) { task.cancel(true) }
                        catch (_: Exception) { task.finish(false) }
                    }
                    task.onCancel { job.cancel() }
                    null
                }
                "device.canPowerOff", "device.powerOff" -> {
                    requireSystem(instance, "system.device")
                    require(bundle.manifest.getInt("api") >= 10) { "power off requires API 10" }
                    require(args.isEmpty())
                    require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
                    // Like every change of the device, a power off answers a real touch: the credit is checked here and
                    // again after the exchange has started, never taken from Lua.
                    val tap = instance.onboardingTapElapsed
                    val task = CapabilityAwait({ !closed && instance.mediaLive.get() }) { values -> worker.post { resume(instance, taskId, values) } }
                    instance.awaits[taskId] = task
                    val job = registryScope.launch {
                        try {
                            fun fresh() = PluginUpdatePolicy.fresh(tap, SystemClock.elapsedRealtime(), TAP_ANSWER_MILLIS)
                            task.finish(if (method == "device.canPowerOff") power.available() else fresh() && power.powerOff())
                        } catch (_: kotlinx.coroutines.CancellationException) { task.cancel(true) }
                        catch (_: Exception) { task.finish(false) }
                    }
                    task.onCancel { job.cancel() }
                    null
                }
                "cast.status" -> {
                    require("media" in instance.permissions) { "media permission required" }
                    castStatus()
                }
                "panel.close" -> { requireSystem(instance, "system.device"); main.post { if (!closed) callbacks.onPanelClose() }; null }
                else -> error("Unavailable API: $method")
            }
        }
    }

    private inner class NavigationCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            fun arg(index: Int) = args.getOrNull(index)
            fun number(index: Int) = (arg(index) as Number).toDouble()
            return when (method) {
                "back.intercept" -> {
                    val on = arg(0) == true
                    main.post { if (!closed) callbacks.onBackIntercept(bundle.id, on) }
                    null
                }
                "tile.animate" -> {
                    val name = arg(0) as? String
                    if (name == null || name !in TileAnimations.names) mapOf("error" to "unknown")
                    else if (!instance.animationGate.allow(name, SystemClock.elapsedRealtime(), TileAnimations.COOLDOWN_MILLIS)) mapOf("error" to "cooldown")
                    else {
                        main.post { if (!closed) callbacks.onTileAnimation(bundle.id, name) }
                        mapOf("ok" to true)
                    }
                }
                "page.focus", "page.release" -> {
                    val id = (arg(0) as String).removePrefix("${bundle.id}.")
                    val page = instance.pages.firstOrNull { it.id == id } ?: error("page does not belong to plugin")
                    val live = arg(1) == true; require(!live || page.live)
                    val answersTap = SystemClock.elapsedRealtime() - (tapped[bundle.id] ?: Long.MIN_VALUE / 2) < TAP_ANSWER_MILLIS
                    val backFrom = instance.backPage
                    main.post { if (!closed) callbacks.onFocus(page.key, live, method == "page.release", answersTap, backFrom) }
                    null
                }
                else -> error("Unavailable API: $method")
            }
        }
    }

    private inner class TimeCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            fun arg(index: Int) = args.getOrNull(index)
            fun number(index: Int) = (arg(index) as Number).toDouble()
            return when (method) {
                "i18n.t" -> {
                    val params = (arg(1) as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v }.orEmpty()
                    instance.strings.format(arg(0) as String, Locale.getDefault(), params) ?: arg(0)
                }
                "time.now" -> WallClock.now().takeIf { it >= 1_577_836_800_000L }
                "time.format" -> {
                    // Named formats (@time, @dateFull, …) follow the system locale and 12/24-hour setting.
                    val pattern = arg(1) as? String ?: "@time"
                    require(pattern.length <= 128)
                    ZoneFormat.format(pattern, number(0).toLong(), Zones.clock(arg(2) as? String))
                }
                "tz.home" -> Zones.home().id
                "tz.info" -> zoneInfo(arg(0) as String)
                "tz.zones" -> {
                    require(bundle.manifest.getInt("api") >= 10) { "tz.zones requires API 10" }
                    val region = (arg(0) as? String)?.uppercase(Locale.ROOT).orEmpty()
                    require(region.matches(Regex("[A-Z]{2}"))) { "region must be an ISO country code" }
                    val locale = Locale.getDefault()
                    val now = WallClock.now()
                    Zones.database?.zones.orEmpty().filter { it.country == region }.map {
                        mapOf("id" to it.id, "city" to ZoneNames.city(it.id, locale), "country" to ZoneNames.country(it.country, locale),
                            "time" to ZoneFormat.format("@time", now, Zones.clock(it.id), locale))
                    }
                }
                "units.get" -> systemValues.units.toMap()
                "units.temperature" -> number(0).let { require(it.isFinite()); systemValues.units.temperature(it) }
                "units.wind" -> number(0).let { require(it.isFinite()); systemValues.units.wind(it) }
                "locale" -> {
                    val locale = Locale.getDefault()
                    mapOf("tag" to locale.toLanguageTag(), "language" to locale.language, "region" to locale.country,
                        "script" to LocaleChain.script(locale), "rtl" to LocaleChain.isRtl(locale), "hour24" to Formats.env.hour24)
                }
                else -> error("Unavailable API: $method")
            }
        }
    }

    private inner class AstroCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            fun arg(index: Int) = args.getOrNull(index)
            fun number(index: Int) = (arg(index) as Number).toDouble()
            return when (method) {
                "location.get" -> {
                    require(arrayValues(bundle.manifest.optJSONArray("permissions")).contains("location")) { "location permission required" }
                    location.get().toMap()
                }
                "astro.sun", "astro.moon" -> {
                    require(arrayValues(bundle.manifest.optJSONArray("permissions")).contains("location")) { "location permission required" }
                    require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
                    instance.awaits[taskId] = null
                    instance.awaits[taskId] = astroWorker.submit {
                        val response = runCatching { astronomy.call(method, args) }
                        worker.post { resume(instance, taskId, if (response.isSuccess) arrayOf(response.getOrThrow(), null)
                            else arrayOf(null, response.exceptionOrNull()?.message ?: "astronomy error")) }
                    }
                    null
                }
                "astro.seasons" -> astronomy.call(method, args)
                else -> error("Unavailable API: $method")
            }
        }
    }

    private inner class ScheduledCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            fun arg(index: Int) = args.getOrNull(index)
            fun number(index: Int) = (arg(index) as Number).toDouble()
            return when (method) {
                "timer.add" -> {
                    val id = number(0).toInt(); val seconds = number(1)
                    require(seconds.isFinite() && seconds in 0.05..2_592_000.0)
                    require(instance.timers.size < 64)
                    val every = arg(2) == true; val align = arg(3) == true
                    val delay = (seconds * 1000).toLong()
                    val timer = object : Runnable {
                        override fun run() {
                            if (!owned(instance) || instance.disabled || instance.lua == null) return
                            if (pending[bundle.id] === instance) { worker.postDelayed(this, 50); return }
                            if (!every) instance.timers.remove(id)
                            execute(instance) { it.timer(id, every) }
                            if (every && instance.timers[id] === this && instance.lua != null) worker.postDelayed(this, if (align) delay - WallClock.now().mod(delay) else delay)
                        }
                    }
                    instance.timers.put(id, timer)?.let(worker::removeCallbacks)
                    worker.postDelayed(timer, if (align) delay - WallClock.now().mod(delay) else delay)
                    null
                }
                "timer.cancel" -> { instance.timers.remove(number(0).toInt())?.let(worker::removeCallbacks); null }
                "sleep" -> {
                    require(taskId != 0 && number(0).isFinite() && number(0) in 0.001..3600.0)
                    require(instance.awaits.size < 8)
                    instance.awaits[taskId] = null
                    worker.postDelayed({ resume(instance, taskId, emptyArray()) }, (number(0) * 1000).toLong())
                    null
                }
                else -> error("Unavailable API: $method")
            }
        }
    }

    private inner class AppsCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            requireSystem(instance, "system.apps")
            require(instance.bundle.manifest.getInt("api") >= 9) { "apps requires API 9" }
            require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
            val requested = if (method == "apps.open") (args.getOrNull(0) as? String)?.takeIf { it.length in 1..320 } ?: error("Invalid app id") else null
            val pages = active.values.flatMap { source ->
                val available = pagesForCatalog(source.pages, source.bundle.manifest.has("main"), source.lua != null, source.disabled).map { it.id }.toSet()
                arrayObjects(source.bundle.manifest.optJSONArray("apps")).filter {
                    it.getString("page") in available && (requested != null || it.optBoolean("listed", true))
                }.map { entry ->
                    moe.kiwi.thinkos.apps.AppEntry("${source.bundle.id}.${entry.getString("page")}", "page",
                        moe.kiwi.thinkos.apps.AppCatalog.label(source.label(entry.getString("title"))), entry.optString("icon"))
                }
            }
            val showAndroid = systemValues.appsAndroid
            val hidden = systemValues.appsHidden
            val locale = Locale.getDefault()
            val job = CapabilityAwait({ !closed && instance.mediaLive.get() }) { values -> worker.post { resume(instance, taskId, values) } }
            instance.awaits[taskId] = job
            job.track(io.submit {
                try {
                    val entries = moe.kiwi.thinkos.apps.AppCatalog.list(pages, if (showAndroid) installedApps.list() else emptyList(), app.packageName, showAndroid, hidden, locale)
                    if (requested == null) job.finish(JSONArray(entries.map { JSONObject(it.toMap()) }).toString())
                    else if (requested == "launcher") main.post {
                        if (job.live()) try { callbacks.onOpenApp(moe.kiwi.thinkos.apps.AppEntry("launcher", "launcher", "")) { job.finish(it) } }
                        catch (error: Exception) { job.finish(false, error.message ?: "unavailable") }
                    }
                    else {
                        val selected = entries.firstOrNull { it.id == requested }
                        if (selected == null) job.finish(false, "unavailable")
                        else main.post {
                            if (job.live()) try { callbacks.onOpenApp(selected) { job.finish(it) } }
                            catch (error: Exception) { job.finish(false, error.message ?: "unavailable") }
                        }
                    }
                } catch (error: Exception) { job.finish(null, error.message ?: "Applications unavailable") }
            })
            return null
        }
    }

    private inner class MediaCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            fun arg(index: Int) = args.getOrNull(index)
            fun number(index: Int) = (arg(index) as Number).toDouble()
            return when (method) {
                "media.load", "media.play", "media.pause", "media.toggle", "media.next", "media.prev", "media.seek",
                "media.volume", "media.stop", "media.shuffle", "media.repeat", "media.jump", "media.live", "media.audioTrack",
                "media.textTrack", "media.probe", "library.list" -> {
                    require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
                    // Playback, storage permission prompts and library scans run on the main/IO threads; the plugin only waits.
                    val job = CapabilityAwait({ !closed && instance.mediaLive.get() }) { values ->
                        worker.post { resume(instance, taskId, values) }
                    }
                    instance.awaits[taskId] = job
                    mediaCapability.call(instance.mediaOwner, instance.permissions, method, args, job, bundle.manifest.getInt("api"))
                    null
                }
                else -> error("Unavailable API: $method")
            }
        }
    }

    private inner class NetworkCalls : HostCapability {
        override fun call(instance: Instance, method: String, args: Array<Any?>, taskId: Int): Any? {
            val bundle = instance.bundle
            fun arg(index: Int) = args.getOrNull(index)
            fun number(index: Int) = (arg(index) as Number).toDouble()
            return when (method) {
                "net.resolve" -> {
                    require(bundle.manifest.getInt("api") >= 10) { "net.resolve requires API 10" }
                    require("network" in instance.grantedPermissions()) { "network permission required" }
                    require(args.size == 1 && arg(0) is String) { "DNS host required" }
                    require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
                    instance.awaits[taskId] = null
                    instance.awaits[taskId] = dns.resolve(arg(0) as String) { response ->
                        val values: Array<Any?> = response.fold({ entries ->
                            arrayOf(entries.map { entry ->
                                linkedMapOf<String, Any>("address" to entry.address).apply {
                                    entry.name?.let { put("name", it) }
                                }
                            }, null)
                        }, { error -> arrayOf(null, error.message ?: "dns unavailable") })
                        worker.post { if (!closed) resume(instance, taskId, values) }
                    }
                    null
                }
                "http.cancel" -> {
                    require(instance.bundle.manifest.getInt("api") >= 10 && "network" in instance.grantedPermissions())
                    val tag = arg(0) as? String ?: error("HTTP tag required")
                    val task = instance.httpTasks.remove(tag)
                    if (task != null) {
                        instance.awaits[task]?.cancel(true)
                        // Leave the current Lua slice before resuming its cancelled sibling.
                        worker.postAtFrontOfQueue { resume(instance, task, arrayOf(null, "HTTP cancelled")) }
                    }
                    task != null
                }
                "http.get", "http.post" -> {
                    require("network" in instance.grantedPermissions()) { "network permission required" }
                    require(taskId != 0 && instance.awaits.size < 8 && (active.values + pending.values).sumOf { it.awaits.size } < 32)
                    val url = arg(0) as String
                    val body = if (method == "http.post") arg(1) as? String else null
                    val options = arg(if (method == "http.post") 2 else 1) as? Map<*, *>
                    val timeout = PluginHttp.timeout(options)
                    val tag = (options?.get("tag") as? String)?.also {
                        require(instance.bundle.manifest.getInt("api") >= 10 && it.matches(HTTP_TAG)) { "Invalid HTTP tag" }
                        require(it !in instance.httpTasks) { "HTTP tag already active" }
                    }
                    if (tag != null) instance.httpTasks[tag] = taskId
                    val expired = Runnable {
                        instance.awaits[taskId]?.cancel(true)
                        resume(instance, taskId, arrayOf(null, "HTTP deadline"))
                    }
                    instance.awaits[taskId] = null
                    instance.awaits[taskId] = io.submit {
                        val response = runCatching { PluginHttp.request(if (method == "http.get") "GET" else "POST", url, body, options) }
                        worker.post {
                            worker.removeCallbacks(expired)
                            resume(instance, taskId, if (response.isSuccess) arrayOf(response.getOrThrow(), null)
                                else arrayOf(null, response.exceptionOrNull()?.message ?: "network error"))
                        }
                    }
                    if (timeout != null) worker.postDelayed(expired, timeout)
                    null
                }
                else -> error("Unavailable API: $method")
            }
        }
    }

    private fun scanDev() {
        if (closed || safe || !BuildConfig.DEBUG) return
        // A scan already queued by an earlier publication can run between the two replacement
        // renames. Treat the previous directory as still published until its replacement exists.
        val present = PluginFiles.developmentDirectories(dev, devFiles.keys)
        val desired = mutableSetOf<String>()
        present.take(32).forEach { (name, file) ->
            // Retain the last working version when a published directory is malformed.
            devFiles[name]?.let(desired::add)
            try {
                val index = PluginFiles.readDirectory(file)
                require(name == index.id) { "development directory must match plugin id" }
                val digest = index.digest
                val oldId = devFiles[name]
                if (oldId != null && devDigests[oldId] == digest) desired.add(oldId)
                else {
                    val bundle = install(index) { path -> PluginFiles.openDirectory(file, path) }
                    require(oldId == null || oldId == bundle.id) { "a development directory cannot change its id" }
                    desired.add(bundle.id)
                    activate(bundle)
                    // Track validated overrides even if startup fails or the digest is quarantined.
                    // Removal must also cancel a candidate that is still suspended in start.
                    devDigests[bundle.id] = digest
                    devFiles[name] = bundle.id
                }
            } catch (e: Exception) { report(name, e) }
        }
        devFiles.keys.toList().filter { name -> present.none { it.first == name } }.forEach(devFiles::remove)
        devDigests.keys.toList().filter { it !in desired }.forEach { id ->
            devDigests.remove(id)
            pending.remove(id)?.terminate(false)
            factory[id]?.let { activate(it) } ?: active.remove(id)?.let { it.terminate(true); settings.unregister(id) }
            previousDirectories.remove(id)
        }
        persistInstalled(); cleanupVersions(); publishCatalog()
    }

    private fun install(index: PluginFiles.Index, open: (String) -> InputStream): Bundle {
        val digest = index.digest
        val staging = File(root, ".stage-$digest")
        val destination = File(root, "${index.id}/${index.version}-$digest")
        // A version directory is only ever published by renaming a verified staging copy, and its name carries the digest of
        // the files. The APK that holds the originals is signature-checked by Android, so copying and hashing them again on
        // every start would only repeat that (about a second of cold start with eight plugins). It is still validated below.
        val installed = destination.isDirectory && runCatching { File(destination, "index.json").readText(Charsets.UTF_8) == index.json.toString() }.getOrDefault(false)
        if (!installed) PluginFiles.deleteTree(staging)
        val source = if (installed) destination else staging
        try {
            if (!installed) PluginFiles.copy(index, staging, open)
            val manifest = readObject(resolve(source, "manifest.json"))
            PluginSchema.validateManifest(manifest)
            require(manifest.getInt("api") <= PluginSchema.API)
            val id = manifest.getString("id"); val version = manifest.getString("version")
            require(id == index.id && version == index.version) { "manifest disagrees with file index" }
            require(id.matches(PLUGIN_ID))
            require(version.matches(PLUGIN_VERSION))
            require(!manifest.has("sources")) { "sources are supported from M1" }
            if (manifest.has("main")) require(resolve(source, manifest.getString("main")).let { it.isFile && it.length() <= MAX_STATE })
            val parsedViews = linkedMapOf<String, JSONObject>()
            val permissions = arrayValues(manifest.optJSONArray("permissions"))
            val api = manifest.getInt("api")
            for (collection in listOf("pages", "widgets")) {
                val ids = mutableSetOf<String>()
                arrayObjects(manifest.optJSONArray(collection)).forEach { item ->
                    require(ids.add(item.getString("id"))) { "duplicate $collection id" }
                    val viewPath = item.getString("view")
                    val view = parsedViews.getOrPut(viewPath) { readObject(resolve(source, viewPath)) }
                    PluginSchema.validateView(view, api)
                    require(!MediaViews.used(view) || permissions.contains("media")) {
                        "controls, video and seekbar need the media permission"
                    }
                    require(!DeviceViews.used(view) || "system.device" in permissions) {
                        "slider and the panel layout need the system.device permission"
                    }
                    if (collection == "pages") {
                        val roles = arrayValues(item.optJSONArray("roles"))
                        val hasRole = "panel" in roles
                        require(hasRole == DeviceViews.isPanelLayout(view)) { "the panel role and the panel layout go together" }
                        require(!hasRole || "system.device" in permissions) { "the panel role needs the system.device permission" }
                        require("launcher" !in roles || "system.apps" in permissions) {
                            "the launcher role needs the system.apps permission"
                        }
                    }
                    require(view.has(if (collection == "pages") "layout" else "template")) { "wrong view kind for $collection" }
                    item.optJSONObject("alternates")?.let { alternates ->
                        alternates.keys().forEach { template ->
                            val altPath = alternates.getString(template)
                            val alternate = parsedViews.getOrPut(altPath) { readObject(resolve(source, altPath)) }
                            PluginSchema.validateView(alternate, api)
                            require(!MediaViews.used(alternate) || permissions.contains("media")) {
                                "controls, video and seekbar need the media permission"
                            }
                            require(alternate.optString("template") == template) { "alternate view has a different template" }
                        }
                    }
                    if (item.has("variants") && view.has("variants")) {
                        fun ids(a: JSONArray) = arrayValues(a).map { if (it is JSONObject) it.getString("id") else it.toString() }
                        require(ids(item.getJSONArray("variants")) == ids(view.getJSONArray("variants"))) { "manifest/view variants disagree" }
                    }
                }
            }
            destination.parentFile!!.mkdirs()
            if (!installed) { if (destination.exists()) PluginFiles.deleteTree(staging) else check(staging.renameTo(destination)) }
            return Bundle(destination, manifest, digest, views = parsedViews)
        } catch (e: Exception) { if (!installed) PluginFiles.deleteTree(staging); throw e }
    }

    private fun publishCatalog() {
        if (loading) return
        linkCommands = active.values.filter { !it.disabled && it.lua != null }.flatMap { instance ->
            instance.publicCommands.keys.map { "plugin." + instance.bundle.id + "." + it }
        }.sorted()
        val pages = active.values.flatMap { instance ->
            pagesForCatalog(instance.pages, hasScript = instance.bundle.manifest.has("main"), scriptRunning = instance.lua != null, disabled = instance.disabled)
                // System roles require actual factory grants, never just a declaration.
                .filter { PluginAuthority.rolesAllowed(it.roles, instance.grantedPermissions()) }
        }.sortedWith(compareBy<PluginPage> { if ("home" in it.roles) 0 else if ("sleep" in it.roles) 1 else 2 }.thenBy { it.key })
        val widgets = active.values.flatMap { it.widgets }
        updateDiagnostics()
        stringTables = active.values.associate { it.bundle.id to it.strings }
        imageOwners = active.values.filter { !it.disabled && (!it.bundle.manifest.has("main") || it.lua != null) }
            .associate { it.bundle.id to it.imageOwner }
        permissionSnapshot = active.values.filter { !it.disabled && (!it.bundle.manifest.has("main") || it.lua != null) }
            .associate { it.bundle.id to it.grantedPermissions() }
        published.keys.retainAll(active.keys)
        refreshConsumers()
        main.post { if (!closed) callbacks.onCatalog(pages, widgets) }
        event(null, "apps")
    }
    private fun noteUserEvent(instance: Instance, elapsed: Long) {
        if (!PublishPolicy.inUserWindow(elapsed, instance.userEventElapsed)) instance.lastFastPublishElapsed = null
        instance.userEventElapsed = elapsed
    }

    private fun publishState(instance: Instance) {
        val now = SystemClock.elapsedRealtime()
        val delay = PublishPolicy.delay(now, instance.userEventElapsed, instance.lastFastPublishElapsed)
        schedulePublish(instance, delay, advance = PublishPolicy.inUserWindow(now, instance.userEventElapsed))
    }

    private fun schedulePublish(instance: Instance, delay: Long, advance: Boolean = false) {
        val due = SystemClock.uptimeMillis() + delay
        instance.publishPending?.let {
            if (!advance || due >= instance.publishDueUptime) return
            worker.removeCallbacks(it)
        }
        val traceEnqueued = InputTrace.publishing()
        val publish = Runnable {
            instance.publishPending = null
            if (active[instance.bundle.id] !== instance || closed) return@Runnable
            val now = SystemClock.elapsedRealtime()
            if (PublishPolicy.inUserWindow(now, instance.userEventElapsed)) instance.lastFastPublishElapsed = now
            val traceNow = InputTrace.publishing()
            val traceEvent = instance.traceEvent.takeIf { traceNow - instance.traceStarted in 0..2_000_000_000L } ?: 0
            instance.traceEvent = 0
            InputTrace.published(traceEvent, maxOf(traceEnqueued, instance.traceStarted))
            val snapshot = instance.state.snapshot()
            // Read before `config` joins the snapshot: an export can only ever carry published state.
            // A candidate still starting shares this state; it publishes when it commits, not half way.
            if (pending[instance.bundle.id] == null && captureExports(instance, snapshot)) refreshConsumers()
            // `config` is reserved: the effective settings, so views can bind {{config.city}}.
            snapshot.put("config", JSONObject(settings.snapshot(instance.bundle.id)))
            // `uses` is reserved too: the public data this plugin declared, so views can bind {{uses.daily.cover}}.
            if (instance.uses.isNotEmpty()) snapshot.put("uses", JSONObject().also { uses ->
                instance.uses.forEach { (alias, use) -> resolveUse(instance, use).value?.let { uses.put(alias, it.value) } }
            })
            // `media` is reserved as well: the OS media session, for plugins that hold the media permission.
            if ("media" in instance.permissions) snapshot.put("media", mediaJson)
            published[instance.bundle.id] = snapshot
            val tracePosted = InputTrace.publishing()
            main.post {
                if (!closed) InputTrace.deliver(traceEvent, tracePosted) { callbacks.onState(instance.bundle.id, snapshot) }
            }
            updateDiagnostics()
        }
        instance.publishPending = publish
        instance.publishDueUptime = due
        worker.postAtTime(publish, due)
    }
    /** Keeps the previous object for an unchanged value: consumers then share it and diff by identity. */
    private fun captureExports(instance: Instance, snapshot: JSONObject): Boolean {
        var changed = instance.exportValues.keys.retainAll(instance.exports.keys)
        instance.exports.forEach { (name, export) ->
            val value = PublicData.read(snapshot, export.path)
            if (value == null) { if (instance.exportValues.remove(name) != null) changed = true }
            else {
                val previous = instance.exportValues[name]
                if (previous?.value === value) return@forEach
                val text = PublicData.encode(value)
                if (previous?.text != text && !PublicData.same(previous?.value, value)) { instance.exportValues[name] = ExportValue(value, text); changed = true }
            }
        }
        return changed
    }
    private fun resolveUse(consumer: Instance, use: PublicUse): UseResolution {
        val provider = active[use.provider]?.takeUnless { it.disabled } ?: return UseResolution(UseStatus.MISSING, use.provider, null)
        val status = PublicData.status(use, provider.exports[use.export], consumer.permissions)
        return UseResolution(status, use.provider, provider.exportValues[use.export].takeIf { status == UseStatus.AVAILABLE })
    }
    /** Republishes only consumers whose data changed, whichever way it did: new value, upgrade, removal or quarantine. */
    private fun refreshConsumers() {
        val authorities = mutableMapOf<String, Map<String, String?>>()
        active.values.filter { it.uses.isNotEmpty() }.forEach { consumer ->
            val resolved = consumer.uses.mapValues { (_, use) -> resolveUse(consumer, use) }
            // Borrowed grants end with the consumer's own, like its imageOwners entry.
            val running = !consumer.disabled && (!consumer.bundle.manifest.has("main") || consumer.lua != null)
            authorities[consumer.bundle.id] = resolved.mapValues { (_, it) -> it.provider.takeIf { _ -> running && it.status == UseStatus.AVAILABLE } }
            val changed = resolved.filter { (alias, next) ->
                val seen = consumer.seenUses[alias]
                if (seen?.status != next.status && next.status != UseStatus.AVAILABLE) {
                    Log.w(TAG, "[plugin:${consumer.bundle.id}] uses.$alias -> ${consumer.uses.getValue(alias).let { "${it.provider}.${it.export}" }}: ${next.status.code}")
                }
                seen?.status != next.status || seen.value !== next.value
            }.keys
            consumer.seenUses = resolved
            if (changed.isNotEmpty()) {
                // A chatty provider must not drive every consumer's main-thread diff at its own rate.
                schedulePublish(consumer, PublicData.CONSUMER_PUBLISH_DELAY)
                changed.forEach { scheduleData(consumer, it) }
            }
        }
        useAuthorities = authorities
    }
    /** The `data` event says which alias changed; the plugin reads it when it wants to, at most once a second. */
    private fun scheduleData(instance: Instance, alias: String) {
        if (!instance.bundle.manifest.has("main") || !instance.dataPending.add(alias)) return
        val elapsed = SystemClock.elapsedRealtime() - (instance.dataDelivered[alias] ?: Long.MIN_VALUE / 2)
        worker.postDelayed({
            instance.dataPending.remove(alias)
            if (active[instance.bundle.id] === instance && !closed) {
                instance.dataDelivered[alias] = SystemClock.elapsedRealtime()
                execute(instance) { it.dispatch("data", arrayOf(alias)) }
            }
        }, (PublicData.DATA_EVENT_INTERVAL - elapsed).coerceAtLeast(0))
    }
    private fun readUse(consumer: Instance, alias: String): Map<String, Any> {
        val use = consumer.uses[alias] ?: return mapOf("error" to "undeclared")
        val resolved = resolveUse(consumer, use)
        if (resolved.status != UseStatus.AVAILABLE) return mapOf("error" to resolved.status.code)
        val value = resolved.value ?: return mapOf("error" to "empty")
        // A large list crosses JNI once as text, like tos.library.list, and must still fit a Lua budget.
        if (!PublicData.fitsLua(value.text)) return mapOf("error" to "too_large")
        return mapOf("text" to value.text)
    }
    private fun callCommand(caller: Instance, target: String, args: Any?): Map<String, Any> {
        if (target !in caller.calls) return mapOf("error" to "undeclared")
        return dispatchPublic(target, args, "plugin", caller.bundle.id)
    }

    @Volatile var linkCommands: List<String> = emptyList(); private set
    fun linkCommand(target: String, args: JSONObject, client: String) {
        val job = java.util.concurrent.FutureTask { dispatchPublic(target, JsonDocument.toHost(args), "link", client) }
        worker.post(job)
        val result = try { job.get(2, java.util.concurrent.TimeUnit.SECONDS) }
        catch (timeout: java.util.concurrent.TimeoutException) { job.cancel(false); throw moe.kiwi.thinkos.link.LinkFault(503, "unavailable") }
        when (result["error"]) {
            null -> Unit
            "cooldown" -> throw moe.kiwi.thinkos.link.LinkFault(429, "cooldown")
            "too_large" -> throw moe.kiwi.thinkos.link.LinkFault(413, "too_large")
            else -> throw moe.kiwi.thinkos.link.LinkFault(404, "unknown_target")
        }
    }

    private fun dispatchPublic(target: String, args: Any?, source: String, origin: String): Map<String, Any> {
        val provider = active[target.substringBefore('.')]?.takeUnless { it.disabled || it.lua == null } ?: return mapOf("error" to "unavailable")
        val command = target.substringAfter('.')
        val cooldown = provider.publicCommands[command] ?: return mapOf("error" to "not_public")
        val encoded = JsonDocument.fromHost(args)
        if (PublicData.encode(encoded).toByteArray(Charsets.UTF_8).size > PublicData.MAX_COMMAND_ARGS) return mapOf("error" to "too_large")
        if (!provider.commandGate.allow(command, SystemClock.elapsedRealtime(), cooldown)) return mapOf("error" to "cooldown")
        val delivered = arrayOf<Any?>(command, JsonDocument.toHost(encoded), source, origin)
        // Never re-enter another plugin from inside this one's slice; its own budget applies.
        worker.post { execute(provider) { it.dispatch("command", delivered) } }
        return mapOf("ok" to true)
    }
    /** City, country, coordinates and today's offset for an IANA id or alias; null if unknown. */
    private fun zoneInfo(id: String): Map<String, Any?>? {
        val canonical = Zones.canonical(id) ?: return null
        val info = Zones.database?.info(canonical) ?: return null
        val locale = Locale.getDefault()
        val type = Zones.clock(canonical).typeAt(WallClock.now())
        return mapOf(
            "id" to canonical, "city" to ZoneNames.city(canonical, locale), "country" to info.country,
            "countryName" to ZoneNames.country(info.country, locale), "area" to ZoneNames.area(canonical),
            "latitude" to info.latitude, "longitude" to info.longitude,
            "offset" to type.offset.toLong(), "dst" to type.dst, "abbreviation" to type.abbreviation,
        )
    }
    private fun configChanged(instance: Instance) {
        execute(instance) { it.dispatch("config", arrayOf(LinkedHashMap(settings.snapshot(instance.bundle.id)))) }
        publishState(instance)
    }
    /** A `system.*` permission is held only by the copy of a plugin that shipped inside the APK. */
    private fun requireSystem(instance: Instance, permission: String) {
        PluginAuthority.requireSystem(permission, instance.permissions, factory[instance.bundle.id]?.digest == instance.bundle.digest)
    }
    /** Only the factory-installed settings plugin may manage settings; a Git copy never gets the permission. */
    private fun requireSettingsAdmin(instance: Instance) {
        require(arrayValues(instance.bundle.manifest.optJSONArray("permissions")).contains("system.settings")) { "system.settings permission required" }
        require(factory[instance.bundle.id]?.digest == instance.bundle.digest) { "system.settings is only granted to built-in plugins" }
    }
    private fun updateDiagnostics() {
        diagnosticSnapshot = active.values.map { instance ->
            PluginDiagnostic(instance.bundle.id, instance.bundle.version, instance.lua?.bytes() ?: 0, instance.disabled, instance.error,
                instance.seenUses.mapNotNull { (alias, it) ->
                    if (it.status != UseStatus.AVAILABLE) "$alias:${it.status.code}" else if (it.value == null) "$alias:empty" else null
                })
        }
    }
    private fun persistInstalled(candidate: Instance? = null) {
        if (loading) return // Initial catalog is committed once, after all bundled candidates.
        val doc = JSONObject()
        (if (candidate == null) active else active + (candidate.bundle.id to candidate)).forEach { (id, instance) -> doc.put(id, JSONObject().put("version", instance.bundle.version).put("directory", instance.bundle.directory.name).put("sha256", instance.bundle.digest)) }
        writeAtomic(File(root, "installed.json"), doc.toString().toByteArray())
    }
    private fun cleanupVersions() {
        if (loading) return
        if (!registryReady) return // Do not delete unloaded registry versions before the first-frame batch.
        val keep = (factory.values.map { it.directory } + pending.values.map { it.bundle.directory } + active.values.map { it.bundle.directory } + previousDirectories.values).map { it.absolutePath }.toSet() + registry.keepDirectories() + registryPreparing
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { plugin ->
            plugin.listFiles()?.filter { it.isDirectory && it.absolutePath !in keep }?.forEach(PluginFiles::deleteTree)
        }
    }
    private fun report(id: String, error: Exception) {
        val message = error.message ?: error.javaClass.simpleName
        Log.e(TAG, "[plugin:$id] $message")
        if (error is LuaFailure && error.step.resourceFailure) {
            Log.e(TAG, "[plugin:$id] slice ${error.step.timing()} phase=${error.phase} task=${error.step.taskId}")
        }
        main.post { if (!closed) callbacks.onError(id, message) }
    }
    companion object {
        private const val TAG = "ThinkOS"
        private const val MAX_STATE = 256 * 1024
        private val NEXT_INSTANCE = AtomicLong()
        private const val TAP_ANSWER_MILLIS = 5_000L
        /** A settings category id as the schema writes it; the settings page ignores one it does not know. */
        private val SETTINGS_SECTION = Regex("[a-z][a-z0-9_-]{0,31}")
        /** Host calls that only read: making one while handling `back` is no reaction to it. */
        private val HTTP_TAG = Regex("[a-zA-Z0-9_-]{1,48}")
        private val PLUGIN_ID = Regex("[a-z][a-z0-9-]{0,63}")
        private val PLUGIN_VERSION = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?")
        private val MODULE_NAME = Regex("[A-Za-z0-9_.-]+")
        private val QUIET_METHODS = setOf("log", "i18n.t", "state.get", "config", "locale", "module", "units.get", "units.temperature", "units.wind", "update.status", "onboarding.status", "device.mode", "device.canSetLocale", "device.canSetTimeZone", "tz.zones", "plugins.installed", "plugins.catalog")
        private fun arrayValues(array: JSONArray?): List<Any> = if (array == null) emptyList() else (0 until array.length()).map(array::get)
        private fun arrayObjects(array: JSONArray?): List<JSONObject> = arrayValues(array).map { it as JSONObject }
        private fun path(state: JSONObject, path: String): Any? {
            if (path.isEmpty()) return state
            var value: Any? = state
            path.split('.').forEach { value = (value as? JSONObject)?.opt(it) }
            return value
        }
        private fun merge(target: JSONObject, source: JSONObject) {
            source.keys().forEach { key ->
                val v = source.get(key); val old = target.optJSONObject(key)
                if (v is JSONObject && old != null) merge(old, v) else target.put(key, v)
            }
        }
        private fun resolve(root: File, relative: String): File = PluginFiles.resolve(root, relative)
        private fun readObject(file: File): JSONObject {
            require(file.isFile && file.length() <= MAX_STATE) { "missing or oversized JSON: ${file.name}" }
            return parseObject(file.readText())
        }
        /** API 3 also accepts an encoded object to avoid large typed-JNI patches on armv7. */
        internal fun statePatch(value: Any?, reserveUses: Boolean = true): JSONObject {
            val patch = if (value is String) {
                // Each UTF-16 code unit needs at most three UTF-8 bytes. Avoid
                // allocating a second copy when length already proves it fits.
                require(value.length <= MAX_STATE / 3 || value.toByteArray(Charsets.UTF_8).size <= MAX_STATE) { "State patch exceeds 256 KiB" }
                parseObject(value)
            } else JsonDocument.fromHost(value) as JSONObject
            require(!patch.has("config")) { "'config' is reserved for the plugin's settings" }
            require(!patch.has("media")) { "'media' is reserved for the OS media session" }
            require(!reserveUses || !patch.has("uses")) { "'uses' is reserved for the plugin's declared public data" }
            return patch
        }
        private fun parseObject(text: String): JSONObject {
            var depth = 0; var quoted = false; var escaped = false
            for (i in 0 until text.length) {
                val c = text[i]
                if (quoted) {
                    if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
                } else when (c) {
                    '"' -> quoted = true
                    '{', '[' -> { depth++; require(depth <= 32) { "JSON nesting exceeds 32" } }
                    '}', ']' -> depth--
                }
            }
            return JSONObject(text)
        }
        private fun InputStream.readBytesLimited(limit: Long): ByteArray {
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) { val n = read(buffer); if (n < 0) break; require(output.size().toLong() + n <= limit); output.write(buffer, 0, n) }
            return output.toByteArray()
        }
        private fun writeAtomic(file: File, bytes: ByteArray) {
            file.parentFile!!.mkdirs()
            val atomic = AtomicFile(file); val output = atomic.startWrite()
            try { output.write(bytes); atomic.finishWrite(output) } catch (e: Exception) { atomic.failWrite(output); throw e }
        }
    }
}
