package moe.kiwi.thinkos.link

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

internal fun ByteArray.linkHex(): String = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal fun AtomicFile.replace(bytes: ByteArray) {
    val output = startWrite()
    try { output.write(bytes); finishWrite(output) }
    catch (error: Exception) { failWrite(output); throw error }
}

internal class LinkIdentity private constructor(val id: String, val fingerprint: ByteArray, private val tls: SSLContext) {
    fun listener(): SSLServerSocket = (tls.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
        enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        enabledCipherSuites = supportedCipherSuites.filter { suite -> suite in CIPHERS }.toTypedArray()
        check(enabledCipherSuites.isNotEmpty())
        needClientAuth = false
    }

    companion object {
        private const val ALIAS = "thinkos-link-identity-v1"
        private val CIPHERS = setOf("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256", "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256")

        @Synchronized fun load(directory: File, alias: String = ALIAS): LinkIdentity {
            val file = AtomicFile(File(directory, "identity"))
            val random = SecureRandom()
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val id = try { file.openRead().use { input -> ByteArray(16).also { java.io.DataInputStream(input).readFully(it); check(input.read() == -1) } } }
            catch (missing: java.io.FileNotFoundException) {
                check(!store.containsAlias(alias)) { "Link identity metadata unavailable" }
                ByteArray(16).also { random.nextBytes(it); file.replace(it) }
            }.linkHex()
            if (!store.containsAlias(alias)) {
                val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .setCertificateSubject(X500Principal("CN=ThinkOS " + id.take(8)))
                    .setCertificateSerialNumber(BigInteger(128, random).max(BigInteger.ONE))
                    .setCertificateNotBefore(Date(946684800000L)).setCertificateNotAfter(Date(4102444799000L)).build())
                generator.generateKeyPair()
            }
            val certificate = store.getCertificate(alias) as X509Certificate
            certificate.verify(certificate.publicKey)
            val key = store.getKey(alias, null) as PrivateKey
            val manager = object : X509ExtendedKeyManager() {
                override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) = alias.takeIf { type == "EC" }
                override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = arrayOf(alias).takeIf { type == "EC" }
                override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
                override fun getClientAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
                override fun getPrivateKey(requested: String?) = key.takeIf { requested == alias }
                override fun getCertificateChain(requested: String?) = arrayOf(certificate).takeIf { requested == alias }
            }
            val tls = SSLContext.getInstance("TLS").apply { init(arrayOf(manager), null, random) }
            return LinkIdentity(id, MessageDigest.getInstance("SHA-256").digest(certificate.encoded), tls)
        }
    }
}
