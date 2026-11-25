package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.net.HttpRequest
import java.net.InetAddress
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class LinkApiTest {
    private var clock = 10000L
    private val id = "123e4567-e89b-42d3-a456-426614174000"
    private val accounts = LinkAccounts(null, {}, { clock }, { 0L }, 1)
    private val events = LinkEvents({ clock }, { error("no connected clients") })
    private val pair = LinkPairing("a".repeat(32), ByteArray(32), { "桌面" }, accounts, { clock }, events::revoke)
    private val hello = LinkHello(1, 1, "a".repeat(32), "桌面", "starfire", LinkApk("0.1.47", 1047), 27, LinkPairingInfo(false, listOf("qr","sas")))
    private fun api(db: LinkAccounts = accounts) = LinkApi(db, pair, events, { hello }, { error("unused") }, { error("unused") }, {}, { null }, {}, { clock })
    private fun request(path: String, method: String = "GET", headers: Map<String,String> = emptyMap(), body: String = "") =
        HttpRequest(method, LinkApi.PREFIX + path, headers, body.toByteArray(), InetAddress.getLoopbackAddress())
    private val version = mapOf("x-link-proto" to "1")
    @After fun stop() { events.stop() }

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
