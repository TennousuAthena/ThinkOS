package moe.kiwi.thinkos.localsend

import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The one transfer the receiver has at a time. A `prepare-upload` first claims the receiver ([claim]), waits for the person at
 * the screen, and then either [open]s a session or lets go ([decline]); the sender's file calls need the session id, the
 * file's own token and the address that opened the session. Nothing here touches the disk or the network.
 */
internal class LocalSendSessions(
    private val now: () -> Long,
    private val random: SecureRandom = SecureRandom(),
    /** A session nobody has written to for this long is dropped. */
    private val idleMillis: Long = 120_000,
    /** After a refusal (or a question nobody answered) the same address is not asked again for this long. */
    private val cooldownMillis: Long = 10_000,
) {
    enum class State { WAITING, RECEIVING, DONE, FAILED }

    class Slot(val offer: LocalSendOffer, val root: String, val token: String) {
        @Volatile var state = State.WAITING
        @Volatile var received = 0L
    }

    class Session(val id: String, val remote: InetAddress, val peer: LocalSendPeer, val slots: Map<String, Slot>, var touched: Long) {
        val total = slots.values.sumOf { it.offer.size }
        val done get() = slots.values.count { it.state == State.DONE }
        val received get() = slots.values.sumOf { if (it.state == State.DONE) it.offer.size else it.received }
        val finished get() = slots.values.none { it.state == State.WAITING || it.state == State.RECEIVING }
    }

    class Ticket internal constructor(internal val remote: InetAddress)

    private var current: Session? = null
    private var asking: Ticket? = null
    private var askingUntil = 0L
    private val refused = LinkedHashMap<String, Long>()

    /** Reserves the receiver for one question of at most [holdMillis]. 409 while another transfer or question is open, 429 right after a refusal. */
    @Synchronized fun claim(remote: InetAddress, holdMillis: Long): Ticket {
        sweepLocked()
        if (current != null || (asking != null && now() < askingUntil)) throw LocalSendFault(409)
        val key = remote.hostAddress.orEmpty()
        refused.entries.removeAll { it.value <= now() }
        if ((refused[key] ?: 0L) > now()) throw LocalSendFault(429)
        return Ticket(remote).also { asking = it; askingUntil = now() + holdMillis }
    }

    /** The request was turned away without asking anyone (nothing to take, no room): the sender is not held back for it. */
    @Synchronized fun release(ticket: Ticket) { if (asking === ticket) asking = null }

    /** The person said no, or never answered: the same address is not asked again at once. */
    @Synchronized fun decline(ticket: Ticket) {
        if (asking !== ticket) return
        asking = null
        refused[ticket.remote.hostAddress.orEmpty()] = now() + cooldownMillis
        while (refused.size > 16) refused.remove(refused.keys.first())
    }

    /** The accepted files, each with its library [LocalSendSessions.Slot.root], become a session; the answer carries the tokens. */
    @Synchronized fun open(ticket: Ticket, peer: LocalSendPeer, accepted: List<Pair<LocalSendOffer, String>>): Session {
        if (asking !== ticket || now() >= askingUntil) { asking = null; throw LocalSendFault(409) }
        asking = null
        require(accepted.isNotEmpty())
        val slots = LinkedHashMap<String, Slot>()
        for ((offer, root) in accepted) slots[offer.id] = Slot(offer, root, hex(16))
        return Session(hex(16), ticket.remote, peer, slots, now()).also { current = it }
    }

    /**
     * Checks an `upload` before its body is accepted, without changing anything: 403 for an unknown session, file or token.
     * The address check is [begin]'s; the head of the request has no peer address yet.
     */
    @Synchronized fun peek(sessionId: String, fileId: String, token: String) { find(sessionId, fileId, token, null) }

    /** Marks the file as being received. 403 for a wrong session, token or address; 409 when another transfer runs or the file is already taken. */
    @Synchronized fun begin(sessionId: String, fileId: String, token: String, remote: InetAddress): Pair<Session, Slot> {
        val (session, slot) = find(sessionId, fileId, token, remote)
        if (slot.state != State.WAITING) throw LocalSendFault(409)
        slot.state = State.RECEIVING
        session.touched = now()
        return session to slot
    }

    private fun find(sessionId: String, fileId: String, token: String, remote: InetAddress?): Pair<Session, Slot> {
        sweepLocked()
        val session = current ?: throw LocalSendFault(403)
        if (session.id != sessionId) throw LocalSendFault(409)
        if (remote != null && remote != session.remote) throw LocalSendFault(403)
        val slot = session.slots[fileId] ?: throw LocalSendFault(403)
        if (!MessageDigest.isEqual(slot.token.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))) throw LocalSendFault(403)
        return session to slot
    }

    /** False once the session was cancelled, ended or timed out: the writer of a file stops there. */
    @Synchronized fun alive(session: Session, slot: Slot): Boolean = current === session && slot.state == State.RECEIVING

    @Synchronized fun progress(session: Session, slot: Slot, received: Long) {
        slot.received = received
        session.touched = now()
    }

    /** Ends one file. Returns true when it was the last one and the session is over. */
    @Synchronized fun finish(session: Session, slot: Slot, ok: Boolean): Boolean {
        if (slot.state == State.RECEIVING) slot.state = if (ok) State.DONE else State.FAILED
        session.touched = now()
        if (current === session && session.finished) { current = null; return true }
        return false
    }

    /** The sender's `cancel`. False when the session is not (or no longer) the caller's. */
    @Synchronized fun cancel(sessionId: String, remote: InetAddress): Boolean {
        val session = current ?: return false
        if (session.id != sessionId || session.remote != remote) return false
        close(session)
        return true
    }

    /** The person at the screen stops the transfer. */
    @Synchronized fun abort(): Session? = current?.also { close(it) }

    /** Drops a session that has been silent for too long; returns it so the screen can be told. */
    @Synchronized fun sweep(): Session? = sweepLocked()

    @Synchronized fun active(): Session? = current

    private fun sweepLocked(): Session? {
        val session = current ?: return null
        if (now() - session.touched <= idleMillis) return null
        close(session)
        return session
    }

    private fun close(session: Session) {
        for (slot in session.slots.values) if (slot.state == State.WAITING || slot.state == State.RECEIVING) slot.state = State.FAILED
        if (current === session) current = null
    }

    private fun hex(bytes: Int) = ByteArray(bytes).also(random::nextBytes).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}
