package moe.kiwi.thinkos

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.ViewTreeObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import moe.kiwi.thinkos.core.Attention
import moe.kiwi.thinkos.core.OnboardingPolicy
import moe.kiwi.thinkos.plugin.PluginPage
import moe.kiwi.thinkos.plugin.PluginWidget
import moe.kiwi.thinkos.plugin.RegistryConsent
import moe.kiwi.thinkos.settings.FieldType
import moe.kiwi.thinkos.settings.SettingField
import moe.kiwi.thinkos.settings.SettingsScope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LinkRegistryProbe : Instrumentation(), NavigationObserver, RendererObserver {
    private lateinit var arguments: Bundle
    private lateinit var host: RuntimeHost
    private lateinit var activity: Activity
    private lateinit var plugin: String
    private var pageJob: Job? = null
    private var page = ""
    private var settingsAvailable = false
    private var beforePairing = ""
    private var pairingResult = "idle"
    private var armed = false
    private var focusLosses = 0
    private var setupFocusLosses = 0
    private var pageChanges = 0
    private var consents = 0
    private var projection = JSONObject()
    private var liveState = JSONObject()
    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
        if (!hasFocus) {
            if (armed) focusLosses++ else setupFocusLosses++
        }
    }

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    override fun onPluginConsent(request: RegistryConsent, result: (Boolean) -> Unit): Boolean {
        consents++
        return false
    }

    override fun onCatalog(pages: List<PluginPage>, widgets: List<PluginWidget>) {
        settingsAvailable = pages.any { "settings" in it.roles }
    }

    override fun onState(pluginId: String, state: JSONObject) {
        if (pluginId == "hub" && state.has("linkRegistryRead")) projection = JSONObject(state.getString("linkRegistryRead"))
        if (pluginId == plugin) liveState = state
    }

    private fun location() = host.store.current.deck.let { it.page + "/" + it.variant }

    private fun snapshot(): JSONObject {
        val vm = host.plugins.diagnostics().singleOrNull { it.id == plugin && !it.disabled && it.error == null }
        return JSONObject().put("pid", Process.myPid()).put("locale", Locale.getDefault().toLanguageTag())
            .put("page", location()).put("focused", activity.window.decorView.hasWindowFocus())
            .put("pairReady", settingsAvailable && host.router.currentPage != null && !host.router.settingsOpen &&
                !host.router.onboardingOpen && activity.hasWindowFocus()).put("pairingResult", pairingResult)
            .put("focusLosses", focusLosses).put("pageChanges", pageChanges).put("consents", consents)
            .put("armed", armed).put("vm", vm?.version ?: JSONObject.NULL)
            .put("luaVersion", liveState.optString("version")).put("denied", liveState.optInt("denied", -1))
            .put("hub", projection)
    }

    override fun onStart() {
        val result = Bundle()
        var success = false
        try {
            check(Build.VERSION.SDK_INT == 27 && targetContext.packageName.matches(Regex("moe[.]kiwi[.]thinkos[.]p4reg[a-f0-9]{12}")))
            check(context.packageName == targetContext.packageName + ".test")
            val mirror = requireNotNull(arguments.getString("mirror"))
            val address = java.net.URI(mirror)
            check(address.scheme == "http" && address.host.matches(Regex("[0-9.]+")) &&
                java.net.InetAddress.getByName(address.host).isSiteLocalAddress && address.port in 1..65535 &&
                address.path.matches(Regex("/reg2b/[a-f0-9]{32}/")) && address.rawQuery == null &&
                address.userInfo == null && address.rawFragment == null)
            plugin = "reg-probe-" + address.path.split('/')[2].take(12)
            val port = requireNotNull(arguments.getString("port")).toInt()
            check(port in 20000..65000)
            val directory = File(targetContext.cacheDir, "link-registry-witness")
            check(directory.mkdir())
            val application = targetContext.applicationContext as ThinkApplication
            val resumed = CountDownLatch(1)
            val lifecycle = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(value: Activity) {
                    if (value is MainActivity) { activity = value; resumed.countDown() }
                }
                override fun onActivityCreated(value: Activity, state: Bundle?) {}
                override fun onActivityStarted(value: Activity) {}
                override fun onActivityPaused(value: Activity) {}
                override fun onActivityStopped(value: Activity) {}
                override fun onActivitySaveInstanceState(value: Activity, state: Bundle) {}
                override fun onActivityDestroyed(value: Activity) {}
            }
            runOnMainSync {
                application.registerActivityLifecycleCallbacks(lifecycle)
                host = application.runtime
                host.settings.setMany("system", mapOf("plugins.mirror" to mirror, "plugins.sources" to "",
                    "plugins.auto_update" to "off", "update.enabled" to false, "update.auto_install" to false,
                    "onboarding.done" to OnboardingPolicy.VERSION, "onboarding.initialized" to true, "link.port" to port))
                check((host.settings.get("system", "plugins.trial_s") as Number).toInt() == 600)
                host.observe(this)
                host.sensors.debugHoldAttention(Attention.AWAKE)
            }
            File(directory, "waiting").writeText("ready")
            check(resumed.await(45, TimeUnit.SECONDS))
            runOnMainSync {
                application.unregisterActivityLifecycleCallbacks(lifecycle)
                activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(focus)
                pageJob = CoroutineScope(Dispatchers.Main.immediate).launch {
                    host.store.state.collect { if (armed && location() != page) pageChanges++ }
                }
            }
            fun reply(sequence: Int, data: JSONObject) {
                val temporary = File(directory, "reply.new")
                temporary.writeText(data.put("sequence", sequence).toString())
                check(temporary.renameTo(File(directory, "reply")))
            }
            reply(0, JSONObject().put("ready", true))
            val command = File(directory, "command")
            val deadline = SystemClock.elapsedRealtime() + 25 * 60_000
            var sequence = 0
            while (!success && SystemClock.elapsedRealtime() < deadline) {
                if (!command.exists()) { SystemClock.sleep(120); continue }
                check(command.length() in 1..256)
                val request = JSONObject(command.readText())
                check(command.delete() && request.getInt("sequence") == ++sequence)
                var data = JSONObject()
                runOnMainSync {
                    when (request.getString("action")) {
                        "pair" -> {
                            check(!armed && pairingResult == "idle" && activity.hasWindowFocus())
                            beforePairing = location()
                            check(host.router.openSettings("system", "link"))
                            pairingResult = "opening"
                            host.link.management("link.openPairing", null) { shown, _ ->
                                activity.runOnUiThread { pairingResult = if (shown == true) "shown" else "refused" }
                            }
                        }
                        "returnFromPairing" -> {
                            check(!armed && pairingResult == "shown" && activity.hasWindowFocus())
                            host.router.closeSettings()
                            check(!host.router.settingsOpen && location() == beforePairing)
                        }
                        "arm" -> {
                            check(!armed && setupFocusLosses > 0 && host.router.currentPage != null && activity.window.decorView.hasWindowFocus())
                            page = location()
                            armed = true
                        }
                        "snapshot" -> Unit
                        "sentinels" -> {
                            val suffix = targetContext.packageName.substringAfterLast('.')
                            val field = SettingField("credential", FieldType.TEXT, "Credential", "", maxLength = 64, secret = true)
                            val scope = "registryprivacy"
                            val secret = "test-secret-" + suffix
                            val place = "Test Place " + suffix
                            val url = "https://example.invalid/fixture/" + suffix + "?marker=private"
                            host.settings.register(SettingsScope(scope, scope, mapOf(field.key to field)))
                            host.settings.set(scope, field.key, secret)
                            host.settings.setMany("system", mapOf("location.name" to place, "location.search_url" to url))
                            check(host.settings.get(scope, field.key) == secret && host.settings.get("system", "location.name") == place &&
                                host.settings.get("system", "location.search_url") == url)
                        }
                        "hub" -> host.plugins.event("hub", "link_registry_read", JSONArray().put(sequence))
                        "offlineTap" -> {
                            check(armed && host.plugins.diagnostics().any { it.id == plugin && it.version == "1.0.0" && !it.disabled })
                            host.plugins.event(plugin, "tap", JSONArray().put("stop"))
                        }
                        "finish" -> success = true
                        else -> error("Unknown fixture command")
                    }
                    data = snapshot()
                }
                reply(sequence, data)
            }
            check(success)
        } catch (failure: Exception) {
            result.putString("failure", failure.javaClass.simpleName)
        } finally {
            runOnMainSync {
                armed = false
                pageJob?.cancel()
                if (::activity.isInitialized) {
                    activity.window.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
                    activity.finish()
                }
                if (::host.isInitialized) host.removeObserver(this)
            }
            result.putString("probe", if (success) "complete" else "failed")
            finish(if (success) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
        }
    }
}
