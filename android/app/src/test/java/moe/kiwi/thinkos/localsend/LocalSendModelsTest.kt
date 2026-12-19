package moe.kiwi.thinkos.localsend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSendModelsTest {
    private val info = """{"alias":"Nice Orange","version":"2.0","deviceModel":"Samsung","deviceType":"mobile","fingerprint":"abc123","port":53317,"protocol":"https","download":true}"""
    private val hash = "a".repeat(64)
    private val file = """{"id1":{"id":"id1","fileName":"my image.png","size":324242,"fileType":"image/png","sha256":"$hash","preview":"data","metadata":{"modified":"2021-01-01T12:34:56Z"}}}"""
    private fun request(files: String = file, peer: String = info) = """{"info":$peer,"files":$files}""".toByteArray()
    private fun fault(status: Int, action: () -> Any?) = assertEquals(status, assertThrows(LocalSendFault::class.java) { action() }.status)
    private fun peer(patch: (String) -> String) = patch(info).toByteArray()

    @Test fun theExampleOfTheSpecParses() {
        val parsed = LocalSendRequest.parse(request())
        assertEquals("Nice Orange", parsed.sender.alias)
        assertEquals(53317, parsed.sender.port)
        assertTrue(parsed.sender.https)
        assertEquals(listOf(LocalSendOffer("id1", "my image.png", 324242, hash)), parsed.offers)
    }

    @Test fun optionalFieldsMayBeMissingOrNull() {
        val minimal = """{"alias":"A","version":"2.1","fingerprint":"f","deviceModel":null,"deviceType":null}"""
        val parsed = LocalSendRequest.parse(request("""{"x":{"id":"x","fileName":"a.jpg","size":0,"sha256":null}}""", minimal))
        assertEquals(53317, parsed.sender.port); assertTrue(parsed.sender.https); assertNull(parsed.sender.model)
        assertNull(parsed.offers.single().sha256)
    }

    @Test fun aPeerOfAnotherMajorVersionOrWithOddFieldsIsRefused() {
        for (version in listOf("3.0", "1.0", "2", "2.", "2.x", "2.0.1", "", "20000.1")) fault(400) { LocalSendRequest.parse(request(peer = info.replace("\"2.0\"", "\"$version\""))) }
        for (port in listOf("0", "65536", "-1", "\"x\"", "1.5", "true")) fault(400) { LocalSendRequest.parse(request(peer = info.replace("53317", port))) }
        fault(400) { LocalSendRequest.parse(request(peer = info.replace("\"https\"", "\"ftp\""))) }
        fault(400) { LocalSendRequest.parse(request(peer = info.replace("\"abc123\"", "\"\""))) }
        fault(400) { LocalSendRequest.parse(request(peer = info.replace("\"abc123\"", "\"a b\""))) }
        fault(400) { LocalSendRequest.parse(request(peer = info.replace("true", "\"yes\""))) }
        for (alias in listOf("", "\\u202e\\u200b", "   ")) fault(400) { LocalSendRequest.parse(request(peer = info.replace("Nice Orange", alias))) }
    }

    @Test fun textThePhoneChoseCannotHideOrImpersonate() {
        assertEquals("Nice Orange", LocalSendText.label("Nice \u200bOrange", 64))
        assertEquals("ab", LocalSendText.label("a\u202eb", 64))
        assertEquals("a b", LocalSendText.label("a\n\t  b", 64))
        assertEquals("Mallory", LocalSendText.label("\u2066Mallory\u2069", 64))
        assertEquals(64, LocalSendText.label("x".repeat(500), 64)!!.length)
        assertEquals("🎵".repeat(5), LocalSendText.label("🎵".repeat(5), 64))
        assertEquals("ab", LocalSendText.label("a\uD800b", 64))
        assertNull(LocalSendText.label("\u0000\u0001", 64))
    }

    @Test fun theFileListIsBounded() {
        fault(400) { LocalSendRequest.parse(request("{}")) }
        val many = (1..101).joinToString(",", "{", "}") { "\"f$it\":{\"id\":\"f$it\",\"fileName\":\"a$it.jpg\",\"size\":1}" }
        fault(400) { LocalSendRequest.parse(request(many)) }
        val hundred = (1..100).joinToString(",", "{", "}") { "\"f$it\":{\"id\":\"f$it\",\"fileName\":\"a$it.jpg\",\"size\":1}" }
        assertEquals(100, LocalSendRequest.parse(request(hundred)).offers.size)
        fault(400) { LocalSendRequest.parse(request("""{"a":{"id":"b","fileName":"a.jpg","size":1}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"a":{"id":"a","fileName":"a.jpg","size":-1}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"a":{"id":"a","fileName":"a.jpg","size":1.5}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"a":{"id":"a","fileName":"a.jpg","size":"7"}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"a":{"id":"a","fileName":"a.jpg"}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"a":{"id":"a","size":1}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"a":{"id":"a","fileName":"a.jpg","size":99999999999999999999}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"a":{"id":"a","fileName":"a.jpg","size":1,"sha256":"xyz"}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"a":{"id":"a","fileName":"${"n".repeat(1025)}","size":1}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"${"k".repeat(129)}":{"fileName":"a.jpg","size":1}}""")) }
        fault(400) { LocalSendRequest.parse(request("""{"a":"b"}""")) }
        assertEquals(4_294_967_296L, LocalSendRequest.parse(request("""{"a":{"id":"a","fileName":"a.mp4","size":4294967296}}""")).offers.single().size)
        assertEquals(hash, LocalSendRequest.parse(request(file.replace(hash, hash.uppercase()))).offers.single().sha256)
    }

    @Test fun malformedBodiesAreAnErrorNeverACrash() {
        val bodies = listOf("", "{", "[]", "null", "\"x\"", "{\"info\":1,\"files\":2}", "{\"info\":{},\"files\":{}}", """{"info":$info}""",
            """{"files":$file}""", """{"info":$info,"files":$file,"info":$info}""", "{\"a\":" + "[".repeat(40) + "]".repeat(40) + "}")
        for (body in bodies) fault(400) { LocalSendRequest.parse(body.toByteArray()) }
        fault(400) { LocalSendRequest.parse(byteArrayOf(0x7b, 0xc3.toByte(), 0x28, 0x7d)) }
        fault(400) { LocalSendRequest.parse(ByteArray(LocalSend.MAX_JSON_BYTES + 1) { 0x20 }) }
    }

    @Test fun announcementsParseAndAreBounded() {
        val packet = """{"alias":"Secret Banana","version":"2.0","deviceModel":"Windows","deviceType":"desktop","fingerprint":"f","port":53317,"protocol":"https","download":true,"announce":true}"""
        val parsed = LocalSendPeer.parsePacket(packet.toByteArray())
        assertTrue(parsed.announce); assertEquals("desktop", parsed.type)
        assertFalse(LocalSendPeer.parsePacket(packet.replace("true,\"announce\":true", "true,\"announce\":false").toByteArray()).announce)
        fault(400) { LocalSendPeer.parsePacket(ByteArray(0)) }
        fault(400) { LocalSendPeer.parsePacket(ByteArray(LocalSend.MAX_PACKET_BYTES + 1) { 0x20 }) }
        fault(400) { LocalSendPeer.parsePacket("{\"alias\":\"x\"}".toByteArray()) }
        fault(400) { LocalSendPeer.parsePacket("garbage".toByteArray()) }
        assertNull(LocalSendPeer.parsePacket(packet.replace("\"desktop\"", "\"Desk Top\"").toByteArray()).type)
    }

    @Test fun queriesAreDecodedAndAmbiguityIsRefused() {
        val query = LocalSendQuery.parse("/api/localsend/v2/upload?sessionId=a%20b&fileId=%E6%96%87&token=t+1")
        assertEquals(mapOf("sessionId" to "a b", "fileId" to "文", "token" to "t 1"), query)
        assertEquals(emptyMap<String, String>(), LocalSendQuery.parse("/x"))
        fault(400) { LocalSendQuery.parse("/x?a=1&a=2") }
        fault(400) { LocalSendQuery.parse("/x?a=%zz") }
        fault(400) { LocalSendQuery.parse("/x?a=" + "v".repeat(257)) }
        fault(400) { LocalSendQuery.parse("/x?" + "a=1&".repeat(300)) }
    }

    @Test fun whatThisDeviceSaysAboutItself() {
        val me = LocalSendSelf("ThinkOS-AB12", "Lenovo StarView", "ff".repeat(32), 53317)
        val about = me.info()
        assertEquals("2.0", about.getString("version")); assertFalse(about.getBoolean("download")); assertFalse(about.has("port"))
        val packet = me.packet(true)
        assertEquals(53317, packet.getInt("port")); assertEquals("https", packet.getString("protocol")); assertTrue(packet.getBoolean("announce"))
        assertFalse(me.packet(false).getBoolean("announce"))
        // What we send must be what we would accept from another device.
        assertEquals("ThinkOS-AB12", LocalSendPeer.parsePacket(packet.toString().toByteArray()).alias)
    }
}
