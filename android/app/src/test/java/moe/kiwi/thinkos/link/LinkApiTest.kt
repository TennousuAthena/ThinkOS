package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.net.HttpRequest
import moe.kiwi.thinkos.net.HttpResponse
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URLEncoder
import java.nio.file.AccessDeniedException
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinkApiTest {
    @get:Rule val sandbox = TemporaryFolder()
    private var clock = 10000L
    private val id = "123e4567-e89b-42d3-a456-426614174000"
    private val accounts = LinkAccounts(null, {}, { clock }, { 0L }, 1)
    private val events = LinkEvents({ clock }, { error("no connected clients") })
    private val pair = LinkPairing("a".repeat(32), ByteArray(32), { "桌面" }, accounts, { clock }, events::revoke)
    private val hello = LinkHello(1, 1, "a".repeat(32), "桌面", "starfire", LinkApk("0.1.47", 1047), 27, LinkPairingInfo(false, listOf("qr","sas")))
    private fun api(db: LinkAccounts = accounts, files: ((HttpRequest, String, LinkClient) -> HttpResponse)? = null, log: (String) -> Unit = {}) =
        LinkApi(db, pair, events, { hello }, { error("unused") }, { error("unused") }, {}, { null }, {}, { clock }, files = files, log = log)
    private fun request(path: String, method: String = "GET", headers: Map<String,String> = emptyMap(), body: String = "") =
        HttpRequest(method, LinkApi.PREFIX + path, headers, body.toByteArray(), InetAddress.getLoopbackAddress())
    private val version = mapOf("x-link-proto" to "1")
    @After fun stop() { events.stop() }

    @Test fun libraryDeletionKeepsLiteralPlusAndReturnsOnlyStructuredFailureCodes() {
        val root = sandbox.newFolder("music")
        val name = "中文 (24) [42]+A%2B&#='“引号”＂ｅé🎵.flac"
        val file = File(root, name).apply { writeText("selected") }
        val other = File(root, name.replace(' ', '+')).apply { writeText("other") }
        val changed = mutableListOf<String>()
        val logged = mutableListOf<String>()
        var fault: Exception? = null
        var writable = true
        val paths = LinkMediaPaths({ fault?.let { throw it }; root }, { writable })
        val library = LinkLibrary(paths, sandbox.newFolder("index"), changed::add)
        val api = api(files = { req, _, _ ->
            library.delete("music", LinkApi.query(req.target).getValue("path"))
            HttpResponse(204)
        }, log = logged::add)
        val auth = version + ("authorization" to "Bearer " + accounts.grant(id, "Mac", "macos"))
        val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        fun delete(query: String = encoded) = api.handle(request("library/music/file?path=$query", "DELETE", auth))
        fun rejected(status: Int, code: String) {
            val reply = delete()
            assertEquals(status, reply.status)
            val detail = LinkFailure.fromJson(JSONObject(String(reply.body, Charsets.UTF_8))).error
            assertEquals(code, detail.code)
            assertEquals(code.replace('_', ' '), detail.message)
            assertEquals(code, logged.last())
        }
        writable = false; rejected(503, "unavailable"); writable = true
        fault = AccessDeniedException(file.path); rejected(403, "forbidden")
        fault = SecurityException(file.path); rejected(403, "forbidden")
        fault = IOException(file.path); rejected(500, "internal")
        fault = IllegalStateException(file.path); rejected(500, "internal")
        assertTrue(changed.isEmpty()); assertTrue(file.exists()); fault = null
        if (root.toPath().fileSystem.supportedFileAttributeViews().contains("posix")) {
            val permissions = java.nio.file.Files.getPosixFilePermissions(root.toPath())
            try {
                java.nio.file.Files.setPosixFilePermissions(root.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"))
                if (!java.nio.file.Files.isWritable(root.toPath())) { rejected(403, "forbidden"); assertTrue(file.exists()); assertTrue(changed.isEmpty()) }
            } finally { java.nio.file.Files.setPosixFilePermissions(root.toPath(), permissions) }
        }
        assertEquals(204, delete().status); assertFalse(file.exists()); assertTrue(other.exists())
        rejected(404, "not_found")
        file.writeText("second"); assertEquals(204, delete(encoded.replace("%20", "+")).status)
        assertFalse(file.exists()); assertEquals("other", other.readText())
        assertEquals(204, delete(encoded.replace("%20", "%2B")).status); assertFalse(other.exists())
        assertEquals(listOf("music", "music", "music"), changed)
    }

    @Test fun urlDelimitersAreSplitBeforeDecodingAndValuesAreDecodedOnce() {
        assertEquals(mapOf("a b" to "x +&#='\"%2F", "empty" to ""),
            LinkApi.query("/test?a+b=x%20%2B%26%23%3D%27%22%252F&empty="))
        val observed = mutableListOf<String>()
        val api = api(files = { _, route, _ -> observed.add(route); HttpResponse(204) })
        val auth = version + ("authorization" to "Bearer " + accounts.grant(id, "Mac", "macos"))
        assertEquals(204, api.handle(request("albums/a+b%20c%252F", headers = auth)).status)
        assertEquals(listOf("albums/a+b c%2F"), observed)
        assertEquals(400, api.handle(request("albums/a%2Fb", headers = auth)).status)
    }

    @Test fun unauthorizedVersionAndBadJson() {
        val api = api()
        assertEquals(200, api.handle(request("hello")).status)
        for (path in listOf("device","state","clients","media/art","commands","events/ticket","events?ticket=unknown"))
            assertEquals(path, 401, api.handle(request(path)).status)
        val token = accounts.grant(id,"Mac","macos")
        val auth = mapOf("authorization" to "Bearer $token")
        assertEquals(400, api.handle(request("clients", headers=auth)).status)
        assertEquals(200, api.handle(request("clients", headers=auth+version)).status)
        assertEquals(400, api.handle(request("commands", "POST", auth+version, "{bad")).status)
        assertEquals(204, api.handle(request("clients/self", "DELETE", auth+version)).status)
        assertEquals(401, api.handle(request("clients", headers=auth+version)).status)
    }

    @Test fun restrictedRoleCannotListOtherClients() {
        val token = "X".repeat(43)
        val control = LinkClient(id,"客人","android","control",0,0,false).toJson()
            .put("digest", LinkSas.encode(java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray())))
        val db = LinkAccounts(JSONObject().put("clients", JSONArray().put(control)).put("failures",0).put("until",0).put("boot",1), {}, { clock }, { 0 }, 1)
        val auth = version + ("authorization" to "Bearer $token")
        assertEquals(403, api(db).handle(request("clients", headers=auth)).status)
        assertEquals(204, api(db).handle(request("clients/self", "DELETE", auth)).status)
    }

    @Test fun ticketsCarryTheVersionIntoAHeaderlessUpgrade() {
        val api = api()
        val auth = mapOf("authorization" to "Bearer " + accounts.grant(id, "Mac", "macos"))
        for (headers in listOf(auth, auth + ("x-link-proto" to "2"))) {
            val rejected = api.handle(request("events/ticket", "POST", headers))
            assertEquals(400, rejected.status)
            assertEquals("proto_unsupported", JSONObject(String(rejected.body, Charsets.UTF_8)).getJSONObject("error").getString("code"))
        }
        val issued = api.handle(request("events/ticket", "POST", auth + version))
        assertEquals(200, issued.status)
        val ticket = LinkTicket.fromJson(JSONObject(String(issued.body, Charsets.UTF_8))).ticket
        val upgrade = mapOf("connection" to "Upgrade", "upgrade" to "websocket", "sec-websocket-version" to "13",
            "sec-websocket-key" to Base64.getEncoder().encodeToString(ByteArray(16)))
        assertEquals(101, api.handle(request("events?ticket=$ticket", headers = upgrade)).status)
        val otherVersion = events.issue(id, 2).ticket
        assertEquals(401, api.handle(request("events?ticket=$otherVersion", headers = upgrade)).status)
    }

    @Test fun ticketsExpireCanOnlyBeUsedOnceAndRespectRevocation() {
        val req = request("events", headers = mapOf("upgrade" to "websocket", "connection" to "Upgrade", "sec-websocket-version" to "13",
            "sec-websocket-key" to Base64.getEncoder().encodeToString(ByteArray(16))))
        val first = events.issue(id,1).ticket
        assertEquals(101, events.upgrade(req,first).status)
        assertEquals(401,(runCatching { events.upgrade(req,first) }.exceptionOrNull() as LinkFault).status)
        val second = events.issue(id,1).ticket
        clock += 30001
        assertEquals(401,(runCatching { events.upgrade(req,second) }.exceptionOrNull() as LinkFault).status)
        val third = events.issue(id,1).ticket
        events.revoke(id)
        assertEquals(401,(runCatching { events.upgrade(req,third) }.exceptionOrNull() as LinkFault).status)
        assertEquals(400,(runCatching { events.upgrade(request("events"),events.issue(id,1).ticket) }.exceptionOrNull() as LinkFault).status)
    }
}
