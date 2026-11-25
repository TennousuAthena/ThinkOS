package moe.kiwi.thinkos

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import moe.kiwi.thinkos.core.Attention
import moe.kiwi.thinkos.core.DeckLayout
import moe.kiwi.thinkos.core.DeckRouter
import moe.kiwi.thinkos.core.Store
import moe.kiwi.thinkos.core.Theme
import moe.kiwi.thinkos.link.LinkDeckDefaults
import moe.kiwi.thinkos.link.LinkDeckRoles
import moe.kiwi.thinkos.plugin.PluginPage
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Proxy
import java.util.Locale
import kotlin.system.exitProcess

object DeckSleepRoleProbe {
    @JvmStatic fun main(args: Array<String>) {
        val deckFile = File(args.single(), "deck.json")
        require(deckFile.parentFile?.isDirectory == true && !deckFile.exists())
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val context = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "deck" && mode == Context.MODE_PRIVATE)
                val type = SharedPreferences::class.java
                return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, arguments ->
                    check(method.name == "getString")
                    arguments[1]
                } as SharedPreferences
            }
        }
        val home = PluginPage("home", "main", "Home", JSONObject(), roles = listOf("home", "ambient"))
        val clock = PluginPage("clock", "face", "Clock", JSONObject(), roles = listOf("ambient", "sleep"))
        val defaults = LinkDeckDefaults(listOf(home.key, clock.key), LinkDeckRoles(home.key, home.key, clock.key))
        val layout = DeckLayout(deckFile, defaults, { page, _ -> page.title }, {})
        val store = Store()
        val events = mutableListOf<String>()
        val router = DeckRouter(context, store, layout, onPageEvent = { plugin, event, payload ->
            events += "$event $plugin.${payload.getString(0)}"
        })
        var failures = 0
        fun step(name: String, page: PluginPage, vararg expected: String, act: () -> Unit) {
            events.clear()
            act()
            val matches = store.current.deck.page == page.key && events == expected.toList()
            if (!matches) failures++
            println("${if (matches) "PASS" else "FAIL"} $name  page=${store.current.deck.page}  events=$events")
        }
        fun theme(value: Theme) {
            store.update { it.copy(theme = value) }
            router.applyTheme(value)
        }
        fun attention(value: Attention) {
            store.update { it.copy(attention = value) }
            router.applyAttention(value)
        }
        step("factory home", home, "page.enter home.main") { router.setPages(listOf(home, clock)) }
        step("factory night", clock, "page.leave home.main", "page.enter clock.face") { theme(Theme.NIGHT) }
        check(router.navigablePages.single().key == clock.key)
        step("factory day and Home", home, "page.leave clock.face", "page.enter home.main") {
            theme(Theme.LIGHT)
            router.homeKey()
        }
        step("assign shared clock", home) {
            val body = JSONObject().put("roles", JSONObject().put("ambient", clock.key))
            layout.modify("PUT", JSONObject.quote(layout.revision), body, Locale.US, false)
        }
        step("arrive at shared clock", clock, "page.leave home.main", "page.enter clock.face") {
            router.open(clock.key)
            attention(Attention.AMBIENT)
        }
        step("shared clock at night", clock) { theme(Theme.NIGHT) }
        check(router.navigablePages.single().key == clock.key)
        step("shared clock enters sleep", clock) { attention(Attention.ASLEEP) }
        step("wake to night-hidden home", clock) { attention(Attention.AWAKE) }
        step("explicitly reopen clock", clock, "page.enter clock.face") { router.open(clock.key) }
        step("day and Home", home, "page.leave clock.face", "page.enter home.main") {
            theme(Theme.LIGHT)
            router.homeKey()
        }
        layout.reset()
        if (failures != 0) exitProcess(1)
    }
}
