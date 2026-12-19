package moe.kiwi.thinkos.net

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpServerStreamTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val failure = AtomicReference<Throwable?>()
    private val counted = AtomicReference<Long?>()
    private val handled = java.util.concurrent.CountDownLatch(1)
    private val server = HttpServer({ it.isLoopbackAddress }, { request ->
        if (request.stream != null) {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            try {
                val buffer = ByteArray(8192)
                while (true) { val n = request.stream.read(buffer); if (n < 0) break; digest.update(buffer, 0, n); total += n }
                counted.set(total)
                HttpResponse(200, listOf("Content-Type" to "text/plain"), (total.toString() + ":" + digest.digest().joinToString("") { "%02x".format(it) }).toByteArray())
            } catch (error: IOException) { failure.set(error); throw error } finally { handled.countDown() }
        } else HttpResponse(200, body = ("small:" + request.body.size).toByteArray())
    }, bodyLimit = { _, _ -> 100 }, streamBody = { _, target -> target.startsWith("/up") }, streamLimit = 10L shl 20, streamIdleMillis = 1500,
        preflight = { _, target, headers -> if (target.contains("deny") || headers["x-deny"] != null) HttpResponse(403) else null })
    private val port = server.start(0, loopback)

    @After fun stop() { server.stop() }

    private fun raw(head: String, body: ByteArray = ByteArray(0), close: Boolean = false): String = Socket(loopback, port).use { socket ->
        socket.soTimeout = 8000
        socket.getOutputStream().apply { write(head.toByteArray(Charsets.ISO_8859_1)); write(body); flush() }
        if (close) socket.shutdownOutput()
        socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
    }
    private fun post(target: String, length: Long?, extra: String = "") =
        "POST $target HTTP/1.1\r\nHost: x\r\n" + (if (length != null) "Content-Length: $length\r\n" else "") + extra + "Connection: close\r\n\r\n"
    private fun hex(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    @Test fun aBodyOfSeveralMegabytesReachesTheHandlerAsAStream() {
        val data = ByteArray(5 shl 20) { (it * 7).toByte() }
        val response = raw(post("/up?a=b", data.size.toLong()), data)
        assertTrue(response, response.startsWith("HTTP/1.1 200"))
        assertTrue(response.endsWith(data.size.toString() + ":" + hex(data)))
    }

    @Test fun theStreamEndsAtTheDeclaredLengthAndAShortSourceIsAnError() {
        val exact = BodyStream(java.io.ByteArrayInputStream(ByteArray(20) { 1 }), 10)
        assertEquals(10, exact.readBytes().size); assertEquals(0L, exact.remaining); assertEquals(-1, exact.read())
        val short = BodyStream(java.io.ByteArrayInputStream(ByteArray(4)), 10)
        org.junit.Assert.assertThrows(IOException::class.java) { short.readBytes() }
    }

    @Test fun aStreamedBodyMustSayHowLongItIsAndHowLongItMayBe() {
        assertTrue(raw(post("/up", null)).startsWith("HTTP/1.1 411"))
        assertTrue(raw("POST /up HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n0\r\n\r\n").startsWith("HTTP/1.1 411"))
        assertTrue(raw(post("/up", (10L shl 20) + 1)).startsWith("HTTP/1.1 413"))
        assertTrue(raw(post("/up", -5)).startsWith("HTTP/1.1 400"))
    }

    @Test fun theHeadCanRefuseABodyBeforeItIsRead() {
        val response = raw(post("/up?deny=1", 4096), ByteArray(4096))
        assertTrue(response, response.startsWith("HTTP/1.1 403"))
        assertNull(counted.get())
        assertTrue(raw(post("/up", 3, "X-Deny: 1\r\n"), byteArrayOf(1, 2, 3)).startsWith("HTTP/1.1 403"))
    }

    @Test fun aPeerThatHangsUpEarlyIsAnErrorNotAShortFile() {
        raw(post("/up", 1000), ByteArray(100), close = true)
        assertTrue(handled.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertNotNull(failure.get()); assertNull(counted.get())
    }

    @Test fun aPeerThatGoesSilentIsDroppedAfterTheIdleTime() {
        val started = System.nanoTime()
        Socket(loopback, port).use { socket ->
            socket.soTimeout = 8000
            socket.getOutputStream().apply { write(post("/up", 1000).toByteArray()); write(ByteArray(10)); flush() }
            assertTrue(handled.await(6, java.util.concurrent.TimeUnit.SECONDS))
        }
        assertNotNull(failure.get())
        assertTrue((System.nanoTime() - started) / 1_000_000 in 1000..5000)
    }

    @Test fun ordinaryRequestsKeepTheirLimitsAndAreUnchanged() {
        assertTrue(raw(post("/other", 5), "hello".toByteArray()).endsWith("small:5"))
        assertTrue(raw(post("/other", 101), ByteArray(101)).startsWith("HTTP/1.1 413"))
        assertEquals(true, raw("GET /other HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").endsWith("small:0"))
    }
}
