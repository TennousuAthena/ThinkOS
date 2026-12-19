package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.net.HttpRequest
import moe.kiwi.thinkos.net.HttpResponse
import moe.kiwi.thinkos.net.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.io.FilterInputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LinkShutdownTest {
    private val loopback = InetAddress.getLoopbackAddress()

    @Test fun concurrentServiceShutdownJoinsAllWorkersWithoutAnUncaughtException() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val initial = Thread.getAllStackTraces().keys
        val failures = ConcurrentLinkedQueue<Throwable>()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (thread.name.startsWith("ThinkOS-Link")) failures.add(error) else previous?.uncaughtException(thread, error)
        }
        try {
            repeat(200) { round -> shutdownRound(round) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            fun workers() = Thread.getAllStackTraces().keys.filter { it !in initial && it.name.startsWith("ThinkOS-Link") && it.isAlive }
            while (workers().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(emptyList<String>(), workers().map { it.name })
            assertTrue(failures.toString(), failures.isEmpty())
        } finally { Thread.setDefaultUncaughtExceptionHandler(previous) }
    }

    private fun shutdownRound(round: Int) {
        val peers = 3
        val entered = CountDownLatch(peers)
        val events = LinkEvents(System::currentTimeMillis) { count ->
            LinkState(1, "AWAKE", "day", "DARK", "clock.face", LinkVolume(0, true), LinkBrightness(60), null, LinkConnectionCount(count.toLong()))
        }
        val headers = mapOf("upgrade" to "websocket", "connection" to "Upgrade", "sec-websocket-version" to "13",
            "sec-websocket-key" to java.util.Base64.getEncoder().encodeToString(ByteArray(16)))
        val request = HttpRequest("GET", "/", headers, byteArrayOf(), loopback)
        val sockets = mutableListOf<Socket>()
        val server = HttpServer({ it.isLoopbackAddress }, { incoming ->
            val ticket = events.issue(incoming.target, 1)
            val response = events.upgrade(request, ticket.ticket)
            HttpResponse(101, response.headers, upgrade = { socket, input ->
                response.upgrade!!.invoke(socket, object : FilterInputStream(input) {
                    override fun read(): Int { entered.countDown(); return super.read() }
                })
            })
        }, threadPrefix = "ThinkOS-Link")
        try {
            val port = server.start(0, loopback)
            repeat(peers) { index ->
                val socket = Socket(loopback, port)
                sockets.add(socket)
                socket.getOutputStream().write("GET /$index HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals(peers, events.connected())
            if (round % 2 == 0) events.revoke("/0") else sockets.first().close()
        } finally {
            try { events.stop() } finally { server.stop(); sockets.forEach { it.close() } }
        }
    }

    @Test fun callbackFailuresAreLoggedAndTheServerStillAcceptsWork() {
        val logs = ConcurrentLinkedQueue<String>()
        val server = HttpServer({ it.isLoopbackAddress }, { request -> when (request.target) {
            "/after" -> HttpResponse(200, afterSent = { throw AssertionError() })
            "/upgrade" -> HttpResponse(101, upgrade = { _, _ -> throw InterruptedException() })
            "/finished" -> HttpResponse(200, onWriteFinished = { throw AssertionError() })
            else -> HttpResponse(200)
        } }, { logs.add(it) }, threadPrefix = "ThinkOS-Link")
        try {
            val port = server.start(0, loopback)
            for (path in listOf("/after", "/upgrade", "/finished", "/ok")) Socket(loopback, port).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                assertTrue(socket.getInputStream().readBytes().toString(Charsets.US_ASCII).startsWith("HTTP/1.1"))
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (logs.size < 3 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(3, logs.size)
        } finally { server.stop() }
    }
}
