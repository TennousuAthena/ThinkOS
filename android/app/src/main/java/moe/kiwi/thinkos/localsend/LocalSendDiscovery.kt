package moe.kiwi.thinkos.localsend

import moe.kiwi.thinkos.link.linkHex
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** At most [perSource] answers to one address and [total] to all of them in [windowMillis]: a forged announcement must not make this device a megaphone. */
internal class LocalSendReplyLimit(private val now: () -> Long, private val perSource: Int = 4, private val total: Int = 20, private val windowMillis: Long = 10_000) {
    private val all = ArrayDeque<Long>()
    private val each = HashMap<String, ArrayDeque<Long>>()

    @Synchronized fun allow(source: String): Boolean {
        val time = now()
        while (all.isNotEmpty() && time - all.first() > windowMillis) all.removeFirst()
        each.values.forEach { while (it.isNotEmpty() && time - it.first() > windowMillis) it.removeFirst() }
        each.entries.removeAll { it.value.isEmpty() }
        val mine = each[source]
        if (all.size >= total || (mine?.size ?: 0) >= perSource || (mine == null && each.size >= 64)) return false
        all.addLast(time)
        each.getOrPut(source) { ArrayDeque() }.addLast(time)
        return true
    }
}

/**
 * Listens on the LocalSend group and introduces this device to every peer that announces itself, the way the protocol asks:
 * first by `register` on the peer's own server, and when that does not work by a multicast reply. Only private addresses are
 * answered, and the port a peer names must be unprivileged.
 */
internal class LocalSendDiscovery(
    private val self: () -> LocalSendSelf?,
    private val accept: (InetAddress) -> Boolean,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val register: (InetAddress, LocalSendPeer, ByteArray) -> Boolean = LocalSendClient::register,
) {
    private var socket: MulticastSocket? = null
    private var pool: ScheduledExecutorService? = null
    private val limit = LocalSendReplyLimit(now)
    @Volatile private var running = false

    @Synchronized fun start(network: NetworkInterface, port: Int) {
        check(!running) { "already running" }
        val group = InetAddress.getByName(LocalSend.GROUP)
        val s = MulticastSocket(null)
        try {
            s.reuseAddress = true
            s.bind(InetSocketAddress(port))
            s.timeToLive = 1
            s.networkInterface = network
            s.joinGroup(InetSocketAddress(group, port), network)
            s.soTimeout = 1000
        } catch (error: IOException) { runCatching { s.close() }; throw error }
        socket = s
        running = true
        val executor = Executors.newScheduledThreadPool(1) { Thread(it, "ThinkOS-LocalSend-Send").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 } }
        pool = executor
        Thread({ receive(s, executor, group, port) }, "ThinkOS-LocalSend-Discovery").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1; start() }
        // UDP is lossy: three announcements close together, as peers do themselves.
        for (delay in listOf(0L, 500L, 1500L)) executor.schedule({ announce(group, port, true) }, delay, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun stop() {
        running = false
        pool?.shutdownNow()
        runCatching { socket?.close() }
        socket = null; pool = null
    }

    private fun announce(group: InetAddress, port: Int, ask: Boolean) {
        val me = self() ?: return
        send(me.packet(ask).toString().toByteArray(Charsets.UTF_8), group, port)
    }

    private fun send(bytes: ByteArray, to: InetAddress, port: Int) {
        try { socket?.send(DatagramPacket(bytes, bytes.size, to, port)) } catch (error: IOException) { log("send failed: " + error.javaClass.simpleName) }
    }

    private fun receive(s: MulticastSocket, executor: ScheduledExecutorService, group: InetAddress, port: Int) {
        val buffer = ByteArray(LocalSend.MAX_PACKET_BYTES + 1)
        while (running) {
            val packet = DatagramPacket(buffer, buffer.size)
            try { s.receive(packet) } catch (_: SocketTimeoutException) { continue } catch (error: IOException) {
                if (running) log("receive failed: " + error.javaClass.simpleName)
                return
            }
            val source = packet.address ?: continue
            if (!accept(source) || packet.length > LocalSend.MAX_PACKET_BYTES) continue
            val peer = try { LocalSendPeer.parsePacket(buffer.copyOf(packet.length)) } catch (_: LocalSendFault) { continue }
            val me = self() ?: continue
            // Our own announcement comes back to us; a reply (`announce` false) needs no answer.
            if (!peer.announce || peer.fingerprint == me.fingerprint || peer.port < 1024) continue
            if (!limit.allow(source.hostAddress.orEmpty())) continue
            try {
                executor.execute {
                    val body = me.info().put("port", me.port).put("protocol", "https").toString().toByteArray(Charsets.UTF_8)
                    if (!register(source, peer, body)) announce(group, port, false)
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) { return }
        }
    }
}

/** The one outbound call LocalSend needs from a receiver: `register` on a peer that just announced itself. */
internal object LocalSendClient {
    fun register(address: InetAddress, peer: LocalSendPeer, body: ByteArray): Boolean = try {
        val socket: Socket = if (peer.https) pinned(peer.fingerprint) ?: return false else Socket()
        socket.use {
            it.soTimeout = 3000
            it.connect(InetSocketAddress(address, peer.port), 2000)
            (it as? SSLSocket)?.startHandshake()
            val host = address.hostAddress.orEmpty().substringBefore('%').let { text -> if (address.address.size == 16) "[$text]" else text }
            val head = "POST ${LocalSend.PREFIX}register HTTP/1.1\r\nHost: $host:${peer.port}\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            it.getOutputStream().apply { write(head.toByteArray(Charsets.ISO_8859_1)); write(body); flush() }
            val line = ByteArray(32)
            var read = 0
            while (read < line.size) { val n = it.getInputStream().read(line, read, line.size - read); if (n < 0) break; read += n; if (line.indexOf('\n'.code.toByte()) in 0 until read) break }
            val status = String(line, 0, read, Charsets.ISO_8859_1).split(' ').getOrNull(1)?.toIntOrNull()
            status != null && status in 200..299
        }
    } catch (_: IOException) { false } catch (_: java.security.GeneralSecurityException) { false }

    /**
     * A TLS socket that trusts exactly one certificate: the one whose SHA-256 the peer announced. Peers generate self-signed
     * certificates, so the announcement is all there is to check; this is the check the protocol defines, not a trust-all.
     */
    @Suppress("CustomX509TrustManager") // pins one SHA-256, rejects everything else
    private fun pinned(announced: String): Socket? {
        val expected = announced.replace(":", "").lowercase(java.util.Locale.ROOT)
        if (expected.length != 64 || expected.any { it !in "0123456789abcdef" }) return null
        val manager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) { throw CertificateException("no client certificates") }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
                val seen = MessageDigest.getInstance("SHA-256").digest(leaf.encoded).linkHex()
                if (!MessageDigest.isEqual(seen.toByteArray(Charsets.ISO_8859_1), expected.toByteArray(Charsets.ISO_8859_1))) throw CertificateException("fingerprint")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), SecureRandom()) }.socketFactory.createSocket()
    }
}
