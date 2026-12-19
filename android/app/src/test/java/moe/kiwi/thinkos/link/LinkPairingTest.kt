package moe.kiwi.thinkos.link

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LinkPairingTest {
    private var time = 1000L
    private var saved: JSONObject? = null
    private fun accounts() = LinkAccounts(saved, { saved = JSONObject(it.toString()) }, { time }, { 0L }, 5)
    private val clients = accounts()
    private val id = "123e4567-e89b-42d3-a456-426614174000"
    private val nonce = ByteArray(32) { it.toByte() }
    private val pairing = LinkPairing("a".repeat(32), ByteArray(32), { "客厅" }, clients, { time }, {})

    private fun start() = pairing.start(LinkSasStart(id, "电脑", "macos", LinkSas.encode(LinkSas.commit(nonce))))
    private fun fault(code: String, action: () -> Any?) {
        val result = runCatching(action).exceptionOrNull()
        assertEquals(code, (result as? LinkFault)?.code)
    }

    @Test fun closedReplayedAndIncorrectReveals() {
        fault("pairing_closed") { start() }
        pairing.open()
        val attempt = start()
        fault("pairing_busy") { pairing.confirm(attempt.pairingId) }
        fault("pairing_busy") { start() }
        fault("pairing_rejected") { pairing.reveal(LinkSasReveal(attempt.pairingId, LinkSas.encode(ByteArray(32)))) }
        fault("pairing_closed") { pairing.reveal(LinkSasReveal(attempt.pairingId, LinkSas.encode(nonce))) }
        time += 120001
        fault("pairing_closed") { start() }
    }

    @Test fun confirmationNeedsBothSidesAndIssuesOneToken() {
        pairing.open()
        val attempt = start()
        pairing.reveal(LinkSasReveal(attempt.pairingId, LinkSas.encode(nonce)))
        assertEquals(LinkSas.code(ByteArray(32), id, nonce, LinkSas.decode(attempt.nd, 32)), pairing.display()?.code)
        val workers = Executors.newSingleThreadExecutor()
        try {
            val answer = workers.submit<LinkPairResult> { pairing.confirm(attempt.pairingId) }
            assertTrue(runCatching { answer.get(80, TimeUnit.MILLISECONDS) }.exceptionOrNull() is java.util.concurrent.TimeoutException)
            assertTrue(clients.clients(null).isEmpty())
            pairing.decide(attempt.pairingId, true)
            val result = answer.get(2, TimeUnit.SECONDS)
            assertEquals(id, clients.authorize("Bearer " + result.token).clientId)
            assertFalse(saved.toString().contains(result.token))
            fault("pairing_closed") { pairing.confirm(attempt.pairingId) }
            assertTrue(clients.remove(id))
            fault("unauthorized") { clients.authorize("Bearer " + result.token) }
        } finally { workers.shutdownNow() }
    }

    @Test fun deviceRejectionReachesClientEvenIfItConfirmsLater() {
        pairing.open()
        val attempt = start()
        pairing.reveal(LinkSasReveal(attempt.pairingId, LinkSas.encode(nonce)))
        pairing.decide(attempt.pairingId, false)
        fault("pairing_rejected") { pairing.confirm(attempt.pairingId) }
    }

    @Test fun wrongSecretsLockPersistentlyAndSuccessfulQrIsSingleUse() {
        pairing.open()
        val bad = LinkQrRequest(id, "电脑", "macos", LinkSas.encode(ByteArray(16)))
        repeat(4) { fault("pairing_rejected") { pairing.qr(bad) } }
        fault("locked") { pairing.qr(bad) }
        fault("locked") { accounts().checkLock() }
        assertNull(pairing.display())
        time += LinkLimits.lockMs + 1
        pairing.open()
        val request = bad.copy(secret = pairing.display()!!.secret)
        val result = pairing.qr(request)
        assertEquals(id, accounts().authorize("Bearer " + result.token).clientId)
        fault("pairing_closed") { pairing.qr(request) }
    }
}
