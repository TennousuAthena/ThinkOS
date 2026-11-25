package moe.kiwi.thinkos.link

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

internal object LinkSas {
    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decode(text: String, size: Int): ByteArray {
        require(text.length == (size * 8 + 5) / 6)
        return Base64.getUrlDecoder().decode(text).also { require(it.size == size && encode(it) == text) }
    }

    fun commit(nonce: ByteArray): ByteArray {
        require(nonce.size == 32)
        return hash("thinkos-link/sas-commit/v1", nonce)
    }

    fun code(fingerprint: ByteArray, clientId: String, clientNonce: ByteArray, deviceNonce: ByteArray): String {
        require(fingerprint.size == 32 && clientNonce.size == 32 && deviceNonce.size == 32)
        require(clientId.matches(Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")))
        val digest = hash("thinkos-link/sas/v1", fingerprint, clientId.toByteArray(Charsets.UTF_8), clientNonce, deviceNonce)
        val prefix = ByteBuffer.wrap(digest).int.toLong() and 0xffffffffL
        return String.format(Locale.ROOT, "%06d", prefix % 1000000)
    }

    private fun hash(label: String, vararg fields: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update(label.toByteArray(Charsets.UTF_8))
        fields.forEach { update(it) }
        digest()
    }
}
