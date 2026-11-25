package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.net.HttpRequest
import moe.kiwi.thinkos.net.HttpResponse
import moe.kiwi.thinkos.net.runNetworkTask
import moe.kiwi.thinkos.update.UpdateJson
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

internal class LinkEvents(private val now: () -> Long, private val state: (Int) -> LinkState,
                          private val log: (String) -> Unit) {
    constructor(now: () -> Long, state: (Int) -> LinkState) : this(now, state, {})
    private data class Ticket(val id: String, val version: Int, val expiry: Long)
    private data class Outgoing(val opcode: Int, val bytes: ByteArray)
    private val tickets = mutableMapOf<String, Ticket>()
    private val pending = mutableMapOf<String, Ticket>()
    private val active = mutableSetOf<Peer>()
    private val pendingMedia = linkedMapOf<String, ArrayDeque<Pair<JSONObject, Set<String>>>>()
    private val nextEvent = mutableMapOf<String, Long>()
    @Volatile private var settingsTick: (() -> Unit)? = null

    fun trackSettings(revisions: () -> Map<String, String>, owners: () -> Set<String>) {
        var previous = revisions()
        var checked = now()
        settingsTick = {
            val stamp = now()
            if (stamp - checked >= 1000) {
                checked = stamp
                val current = revisions()
                val changes = (previous.keys + current.keys).filter { previous[it] != current[it] }
                if (changes.isNotEmpty()) {
                    val allowed = owners()
                    changes.forEach { scope -> mediaEvent(LinkSettingsEvent("settings", scope, current[scope] ?: "removed").toJson(), allowed) }
                }
                previous = current
            }
        }
    }
    @Synchronized fun mediaEvent(payload: JSONObject, owners: Set<String>) {
        if (closed || active.none { it.id in owners }) return
        val type = payload.getString("type")
        val key = type + "/" + listOf("id", "root", "albumId", "scope").firstOrNull { payload.has(it) }?.let(payload::getString).orEmpty()
        if (key !in pendingMedia && pendingMedia.size >= 256) pendingMedia.remove(pendingMedia.keys.first())
        val queue = pendingMedia.getOrPut(key) { ArrayDeque() }
        if (type != "plugin") queue.clear() else if (queue.size >= 2) queue.removeFirst()
        queue.addLast(payload to owners)
    }
    private val random = SecureRandom()
    private var closed = false
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "ThinkOS-Link-Events").apply { isDaemon = true } }

    init { timer.scheduleWithFixedDelay({ runNetworkTask("event update", log) { publish() } }, 250, 250, TimeUnit.MILLISECONDS) }

    private fun prune() {
        val stamp = now()
        tickets.entries.removeAll { it.value.expiry <= stamp }
        pending.entries.removeAll { it.value.expiry <= stamp }
    }

    @Synchronized fun issue(id: String, version: Int): LinkTicket {
        prune()
        if (closed) throw LinkFault(503, "unavailable")
        if (tickets.values.count { it.id == id } >= LinkLimits.webSocketsPerClient) throw LinkFault(429, "rate_limited")
        val key = LinkSas.encode(ByteArray(32).also(random::nextBytes))
        tickets[key] = Ticket(id, version, now()+LinkLimits.ticketMs)
        return LinkTicket(key, LinkLimits.ticketMs.toLong())
    }

    @Synchronized fun upgrade(request: HttpRequest, key: String): HttpResponse {
        prune()
        val ticket = tickets.remove(key) ?: throw LinkFault(401, "unauthorized")
        if (closed || ticket.version != LinkApi.VERSION) throw LinkFault(401, "unauthorized")
        val headers = request.headers
        val clientKey = headers["sec-websocket-key"].orEmpty()
        if (request.method != "GET" || !headers["upgrade"].equals("websocket", true) || headers["sec-websocket-version"] != "13" ||
            headers["connection"].orEmpty().split(',').none { it.trim().equals("upgrade", true) } ||
            clientKey.length != 24 || runCatching { Base64.getDecoder().decode(clientKey).size }.getOrNull() != 16) throw LinkFault(400, "bad_request")
        if (active.count { it.id == ticket.id } + pending.values.count { it.id == ticket.id } >= LinkLimits.webSocketsPerClient) throw LinkFault(429, "rate_limited")
        pending[key] = ticket
        val digest = MessageDigest.getInstance("SHA-1").digest((clientKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
        val response = listOf("Upgrade" to "websocket", "Sec-WebSocket-Accept" to Base64.getEncoder().encodeToString(digest))
        return HttpResponse(101, response, upgrade = { socket, input ->
            val peer = Peer(ticket.id, socket)
            val admitted = synchronized(this) { !closed && pending.remove(key) == ticket && active.add(peer) }
            if (admitted) {
                try { peer.run(input) } finally { synchronized(this) { active.remove(peer) }; peer.finish() }
            }
        })
    }

    @Synchronized fun connected() = active.map { it.id }.distinct().size
    @Synchronized fun revoke(id: String) {
        tickets.entries.removeAll { it.value.id == id }
        pending.entries.removeAll { it.value.id == id }
        active.filter { it.id == id }.forEach { it.close(4001) }
    }

    fun stop() {
        val peers = synchronized(this) {
            closed = true
            tickets.clear(); pending.clear()
            active.toList().also { peers -> peers.forEach { it.close(1001) } }
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        try {
            for (peer in peers) peer.writerDone.await((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            timer.shutdown()
        }
    }

    private fun publish() {
        val peers = synchronized(this) { active.toList() }
        if (peers.isEmpty()) return
        val snap = state(peers.map { it.id }.distinct().size)
        peers.forEach { it.update(snap) }
        settingsTick?.invoke()
        val batch = synchronized(this) {
            val stamp = now()
            nextEvent.entries.removeAll { stamp >= it.value }
            val key = pendingMedia.keys.firstOrNull { it !in nextEvent }
            if (key != null) when (key.substringBefore('/')) {
                "settings", "update", "plugins" -> nextEvent[key] = stamp + 1000
                "plugin" -> nextEvent[key] = stamp + 500
            }
            key?.let {
                val queue = pendingMedia.getValue(it)
                queue.removeFirst().also { if (queue.isEmpty()) pendingMedia.remove(key) }
            }
        }
        batch?.let { (payload, owners) -> peers.filter { it.id in owners }.forEach { it.text(payload) } }
    }

    private inner class Peer(val id: String, private val socket: Socket) {
        val writerDone = CountDownLatch(1)
        private val queue = ArrayDeque<Outgoing>()
        private val signal = java.lang.Object()
        private var queued = 0
        private var closing = false
        private var previous: JSONObject? = null
        private var sentRev = -1L
        @Volatile private var pong = now()
        private var ping = now()

        fun update(snap: LinkState) {
            if (now()-pong >= LinkLimits.pongTimeoutMs) { close(4000); return }
            if (now()-ping >= LinkLimits.pingMs) { ping = now(); text(LinkHeartbeat("ping").toJson()) }
            if (snap.rev == sentRev) return
            val full = snap.toJson()
            val before = previous
            if (before == null) text(LinkStateEvent("state", snap.rev, snap).toJson()) else {
                val changed = JSONObject()
                for (key in full.keys()) if (key != "rev" && full.get(key).toString() != before.opt(key)?.toString()) changed.put(key, full.get(key))
                text(LinkPatchEvent("patch", snap.rev, changed).toJson())
            }
            previous = full
            sentRev = snap.rev
        }

        fun text(payload: JSONObject) = enqueue(Outgoing(1, payload.toString().toByteArray(Charsets.UTF_8)))
        private fun enqueue(frame: Outgoing) = synchronized(signal) {
            if (!closing) {
                if (frame.bytes.size > LinkLimits.frameBytes || queued + frame.bytes.size + 10 > LinkLimits.queueBytes) close(4008)
                else { queue.addLast(frame); queued += frame.bytes.size + 10; signal.notifyAll() }
            }
        }

        fun close(code: Int) = synchronized(signal) {
            if (!closing) {
                closing = true
                queue.clear()
                queue.add(Outgoing(8, byteArrayOf((code ushr 8).toByte(), code.toByte())))
                signal.notifyAll()
                try {
                    timer.schedule({ runNetworkTask("close event socket", log) { socket.close() } }, 300, TimeUnit.MILLISECONDS)
                } catch (_: RejectedExecutionException) {
                    runNetworkTask("close event socket", log) { socket.close() }
                }
            }
        }

        fun finish() = synchronized(signal) { closing = true; signal.notifyAll() }

        private fun writeLoop() {
            try {
                val out = DataOutputStream(socket.getOutputStream())
                while (true) {
                    val frame = synchronized(signal) {
                        while (queue.isEmpty() && !closing) signal.wait()
                        (queue.pollFirst() ?: return).also { queued = (queued - it.bytes.size - 10).coerceAtLeast(0) }
                    }
                    out.writeByte(0x80 or frame.opcode)
                    when (val size = frame.bytes.size) {
                        in 0..125 -> out.writeByte(size)
                        in 126..65535 -> { out.writeByte(126); out.writeShort(size) }
                        else -> { out.writeByte(127); out.writeLong(size.toLong()) }
                    }
                    out.write(frame.bytes); out.flush()
                    if (frame.opcode == 8) return
                }
            } finally { writerDone.countDown(); runCatching { socket.close() } }
        }

        fun run(input: InputStream) {
            socket.soTimeout = LinkLimits.pongTimeoutMs + 1000
            val writer = Thread({ runNetworkTask("event writer", log) { writeLoop() } }, "ThinkOS-Link-WebSocket").apply { isDaemon = true; start() }
            val reader = DataInputStream(input)
            var partial: ByteArrayOutputStream? = null
            var window = now()
            var messages = 0
            try {
                while (!socket.isClosed) {
                    val first = reader.readUnsignedByte()
                    val second = reader.readUnsignedByte()
                    val opcode = first and 15
                    val final = first and 128 != 0
                    require(first and 112 == 0 && second and 128 != 0 && opcode in setOf(0, 1, 8, 9, 10))
                    val marker = second and 127
                    val size = when (marker) {
                        126 -> reader.readUnsignedShort().toLong().also { require(it >= 126) }
                        127 -> reader.readLong().also { require(it >= 65536) }
                        else -> marker.toLong()
                    }
                    require(size in 0..LinkLimits.frameBytes.toLong() && (opcode < 8 || (final && size <= 125)))
                    val mask = ByteArray(4).also(reader::readFully)
                    val bytes = ByteArray(size.toInt()).also(reader::readFully)
                    for (index in bytes.indices) bytes[index] = (bytes[index].toInt() xor mask[index and 3].toInt()).toByte()
                    if (now()-window >= 1000) { window = now(); messages = 0 }
                    if (++messages > LinkLimits.eventsPerSecond) { close(4008); break }
                    when (opcode) {
                        8 -> { require(bytes.size != 1); close(1000); break }
                        9 -> enqueue(Outgoing(10, bytes))
                        10 -> Unit
                        else -> {
                            require((opcode == 1) == (partial == null))
                            val message = partial ?: ByteArrayOutputStream()
                            require(message.size() + bytes.size <= LinkLimits.frameBytes)
                            message.write(bytes)
                            partial = if (final) null else message
                            if (final && UpdateJson.read(message.toByteArray(), LinkLimits.frameBytes).optString("type") == "pong") pong = now()
                        }
                    }
                }
            } catch (error: Exception) { close(if (error is java.net.SocketTimeoutException) 4000 else 1002) }
            finally {
                try { writer.join(400) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } finally { finish() }
            }
        }
    }
}
