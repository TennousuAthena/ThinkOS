package moe.kiwi.thinkos.link

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class LinkPairing(
    private val deviceId: String,
    private val fingerprint: ByteArray,
    private val name: () -> String,
    private val accounts: LinkAccounts,
    private val now: () -> Long,
    private val granted: (String) -> Unit,
    private val random: SecureRandom = SecureRandom(),
) {
    data class Display(val secret: String, val remainingMs: Long, val pairingId: String?, val code: String?)
    private data class Exchange(val request: LinkSasStart, val id: String, val nonce: ByteArray, var code: String? = null,
                                var approved: Boolean = false, var waiting: Boolean = false, var denied: Boolean = false)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var expires = 0L
    private var secret = ByteArray(0)
    private var exchange: Exchange? = null
    private var denied: Pair<String, Long>? = null

    private fun bytes(size: Int) = ByteArray(size).also(random::nextBytes)

    fun open() = lock.withLock {
        accounts.checkLock()
        clear()
        denied = null
        secret = bytes(16)
        expires = now() + LinkLimits.windowMs
    }

    fun display(): Display? = lock.withLock {
        if (expires <= now()) { clear(); return null }
        Display(LinkSas.encode(secret), expires-now(), exchange?.id, exchange?.code)
    }

    fun close() = lock.withLock { clear() }

    private fun clear() {
        secret.fill(0)
        secret = ByteArray(0)
        expires = 0
        exchange = null
        changed.signalAll()
    }

    private fun window() {
        accounts.checkLock()
        if (expires <= now()) { clear(); throw LinkFault(409, "pairing_closed") }
    }

    private fun reject() {
        try { accounts.fail() } catch (locked: LinkFault) { clear(); throw locked }
        throw LinkFault(403, "pairing_rejected")
    }

    private fun complete(clientId: String, clientName: String, platform: String): LinkPairResult {
        val token = accounts.grant(clientId, clientName, platform)
        clear()
        granted(clientId)
        return LinkPairResult(deviceId, name(), token, "owner")
    }

    fun qr(request: LinkQrRequest): LinkPairResult = lock.withLock {
        window()
        if (exchange != null) throw LinkFault(409, "pairing_busy")
        if (!MessageDigest.isEqual(LinkSas.decode(request.secret, 16), secret)) reject()
        complete(request.clientId, request.name, request.platform)
    }

    fun start(request: LinkSasStart): LinkSasChallenge = lock.withLock {
        window()
        if (exchange != null) throw LinkFault(409, "pairing_busy")
        val attempt = Exchange(request, LinkSas.encode(bytes(16)), bytes(32))
        exchange = attempt
        LinkSasChallenge(attempt.id, LinkSas.encode(attempt.nonce))
    }

    private fun active(id: String): Exchange {
        window()
        return exchange?.takeIf { it.id == id } ?: throw LinkFault(409, "pairing_closed")
    }

    fun reveal(request: LinkSasReveal) = lock.withLock {
        val attempt = active(request.pairingId)
        if (attempt.code != null) throw LinkFault(409, "pairing_busy")
        val clientNonce = LinkSas.decode(request.nc, 32)
        if (!MessageDigest.isEqual(LinkSas.commit(clientNonce), LinkSas.decode(attempt.request.commit, 32))) {
            exchange = null
            reject()
        }
        attempt.code = LinkSas.code(fingerprint, attempt.request.clientId, clientNonce, attempt.nonce)
    }

    fun decide(id: String?, accept: Boolean) = lock.withLock {
        if (expires <= now()) { clear(); return }
        val attempt = exchange
        if (accept) {
            if (attempt == null || attempt.id != id || attempt.code == null) return
            attempt.approved = true
            changed.signalAll()
        } else {
            if (attempt?.id != id) return
            attempt?.let { it.denied = true; denied = it.id to expires }
            clear()
            if (attempt != null) accounts.fail()
        }
    }

    fun cancel(id: String) = lock.withLock {
        val attempt = active(id)
        attempt.denied = true
        clear()
        accounts.fail()
    }

    fun confirm(id: String): LinkPairResult = lock.withLock {
        if (denied?.let { it.first == id && it.second > now() } == true) {
            denied = null
            throw LinkFault(403, "pairing_rejected")
        }
        val attempt = active(id)
        if (attempt.code == null || attempt.waiting) throw LinkFault(409, "pairing_busy")
        attempt.waiting = true
        val deadline = minOf(expires, now() + LinkLimits.confirmMs)
        while (exchange === attempt && !attempt.approved && now() < deadline) changed.await(deadline - now(), TimeUnit.MILLISECONDS)
        if (attempt.denied) throw LinkFault(403, "pairing_rejected")
        if (now() >= deadline) {
            if (exchange === attempt) clear()
            throw LinkFault(408, "pairing_timeout")
        }
        if (exchange !== attempt || !attempt.approved) throw LinkFault(409, "pairing_closed")
        complete(attempt.request.clientId, attempt.request.name, attempt.request.platform)
    }
}
