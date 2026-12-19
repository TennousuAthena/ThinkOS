package moe.kiwi.thinkos.core

import moe.kiwi.thinkos.link.*
import moe.kiwi.thinkos.plugin.PluginPage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class DeckLayoutTest {
    @get:Rule val tmp = TemporaryFolder()
    private val defaults = LinkDeckDefaults(listOf("home.main", "clock.face", "tiles.apps", "tiles.main"),
        LinkDeckRoles("home.main", "home.main", "clock.face"))
    private val roles = mapOf("home.main" to listOf("home", "ambient"), "clock.face" to listOf("ambient", "sleep"),
        "tiles.main" to listOf("home"), "tiles.apps" to listOf("launcher"), "settings.form" to listOf("settings"),
        "panel.sheet" to listOf("panel"), "welcome.main" to listOf("onboarding"))
    private fun page(key: String, declared: List<String> = roles[key].orEmpty()) = PluginPage(key.substringBefore('.'),
        key.substringAfter('.'), key, JSONObject(), roles = declared, live = key == "film.live", app = key == "app.main")
    private val pages get() = (roles.keys + listOf("film.live", "app.main")).map { page(it) }
    private fun layout(): DeckLayout = DeckLayout(File(tmp.root, "deck.json"), defaults, { p, tag -> tag.language + p.title }, {})
        .also { it.catalog(pages) }
    private fun DeckLayout.put(data: String, rev: String = revision) = modify("PUT", "\"" + rev + "\"", JSONObject(data), Locale.CHINESE, false)
    @Test fun defaultOrderSurvivesCandidateChangesAndRestoresAfterRestart() {
        val store = layout()
        assertEquals(defaults.order, store.effective(false).order)
        assertEquals(defaults.roles, store.effective(false).roles)
        assertEquals("tiles.apps", store.put("""{"order":["tiles.apps"]}""").order.first())
        val custom = store.put("""{"order":["tiles.main"],"hidden":["tiles.apps"],"roles":{"home":"tiles.main","ambient":"clock.face"}}""")
        assertEquals(listOf("tiles.main", "home.main", "clock.face"), custom.order)
        assertEquals("clock.face", custom.roles.sleep)
        assertTrue(custom.pages.first().title.startsWith("zh"))
        val reopened = layout()
        assertEquals(custom.order, reopened.effective(false).order)
        assertEquals(defaults.order, reopened.effective(true).order)
        reopened.reset()
        assertFalse(reopened.configured)
        assertFalse(File(tmp.root, "deck.json").exists())
        assertEquals(defaults.roles, reopened.effective(false).roles)
    }
    @Test fun enteringAndLeavingCatalogNeverAssignsADeclaredRoleAutomatically() {
        val store = layout()
        val extra = page("new.page", listOf("ambient"))
        val revision = store.revision
        store.catalog(pages + extra)
        assertNotEquals(revision, store.revision)
        assertEquals("new.page", store.effective(false).order.last())
        assertEquals("home.main", store.effective(false).roles.ambient)
        store.put("""{"order":["new.page"],"roles":{"ambient":"new.page"}}""")
        store.catalog(pages)
        assertEquals(defaults.order, store.effective(false).order)
        assertEquals(defaults.roles, store.effective(false).roles)
        store.catalog(pages + page("new.page"))
        assertEquals(defaults.roles, store.effective(false).roles)
    }
    @Test fun invalidEntriesRejectTheWholeWrite() {
        val store = layout()
        val cases = mapOf("{order:['missing.page']}" to "unknown_page", "{hidden:['app.main']}" to "not_navigable",
            "{order:['film.live']}" to "not_navigable", "{hidden:['settings.form']}" to "not_navigable",
            "{order:['settings.form']}" to "not_navigable", "{order:['panel.sheet']}" to "not_navigable",
            "{hidden:['panel.sheet']}" to "not_navigable", "{order:['welcome.main']}" to "not_navigable",
            "{hidden:['welcome.main']}" to "not_navigable",
            "{order:['tiles.apps'],hidden:['tiles.apps']}" to "duplicate", "{roles:{sleep:'tiles.main'}}" to "role_not_declared",
            "{hidden:['home.main']}" to "home_hidden", "{roles:{launcher:'tiles.apps'}}" to "role_not_declared")
        for ((input, reason) in cases) {
            val rev = store.revision
            try { store.put(input); fail(input) } catch (error: LinkFault) {
                assertEquals(400, error.status); assertEquals(reason, error.problems!!.single().reason)
            }
            assertEquals(rev, store.revision); assertFalse(store.configured)
        }
    }
    @Test fun corruptFileAndStaleRevisionLeaveDefaultAvailable() {
        File(tmp.root, "deck.json").writeText("{bad")
        val store = layout()
        assertTrue(store.configured); assertEquals(defaults.order, store.effective(false).order)
        assertNotEquals(store.describe(Locale.US, true).rev, store.describe(Locale.US, false).rev)
        assertEquals(428, runCatching { store.modify("DELETE", null, null, Locale.US, false) }.exceptionOrNull().let { (it as LinkFault).status })
        val workers = Executors.newFixedThreadPool(2)
        val rev = store.revision
        val start = CountDownLatch(1)
        try {
            val pending = listOf("tiles.main", "home.main").map { home -> workers.submit<Int> {
                start.await()
                try { store.put(JSONObject().put("roles", JSONObject().put("home", home)).toString(), rev); 200 }
                catch (error: LinkFault) { assertEquals(store.revision, error.rev); error.status }
            } }
            start.countDown(); assertEquals(listOf(200,412), pending.map { it.get() }.sorted())
        } finally { workers.shutdownNow() }
        store.reset(); assertEquals(defaults.roles, layout().effective(false).roles)
    }
}
