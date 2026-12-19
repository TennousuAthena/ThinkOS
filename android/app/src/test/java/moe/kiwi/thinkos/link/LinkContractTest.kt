package moe.kiwi.thinkos.link

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LinkContractTest {
    private val vector = JSONObject(File(System.getProperty("tzdata.dir") ?: "../../shared/tzdata")
        .parentFile.resolve("protocol/schema/link/sas-vector.json").readText())

    @Test fun samePublicVectorAndChangedCertificate() {
        val client = vector.getString("clientId")
        val fingerprint = vector.getString("fpHex").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val clientNonce = LinkSas.decode(vector.getString("nc"), 32)
        val deviceNonce = LinkSas.decode(vector.getString("nd"), 32)
        assertEquals(vector.getString("commit"), LinkSas.encode(LinkSas.commit(clientNonce)))
        assertEquals(vector.getString("code"), LinkSas.code(fingerprint, client, clientNonce, deviceNonce))
        fingerprint[0]++
        assertNotEquals(vector.getString("code"), LinkSas.code(fingerprint, client, clientNonce, deviceNonce))
    }

    @Test fun nativeOnlyPairingKeepsWebClientRecordsReadable() {
        val client = LinkClient(vector.getString("clientId"), "QA", "web", "control", 0, 0, false)
        assertEquals("web", LinkClient.fromJson(client.toJson()).platform)
        val request = client.toJson().put("secret", LinkSas.encode(ByteArray(16))).put("commit", vector.getString("commit"))
        assertThrows(IllegalArgumentException::class.java) { LinkQrRequest.fromJson(request) }
        assertThrows(IllegalArgumentException::class.java) { LinkSasStart.fromJson(request) }
        request.put("platform", "ios")
        assertEquals("ios", LinkQrRequest.fromJson(request).platform)
        assertEquals("ios", LinkSasStart.fromJson(request).platform)
    }

    @Test fun acceptsExtraFieldsAndBoundsNamesByBytes() {
        val json = JSONObject().put("clientId", vector.getString("clientId")).put("name", "客厅")
            .put("platform", "macos").put("commit", vector.getString("commit")).put("extra", true)
        assertEquals("客厅", LinkSasStart.fromJson(json).name)
        json.put("name", "猫".repeat(22))
        assertTrue(runCatching { LinkSasStart.fromJson(json) }.isFailure)
        assertTrue(runCatching { LinkVolume.fromJson(JSONObject().put("level", 1.5).put("muted", false)) }.isFailure)
        assertTrue(runCatching { LinkSas.decode(vector.getString("nc") + "=", 32) }.isFailure)
    }
}
