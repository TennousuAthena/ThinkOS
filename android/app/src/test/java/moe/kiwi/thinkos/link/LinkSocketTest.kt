package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.net.HttpResponse
import moe.kiwi.thinkos.net.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket

internal fun DataInputStream.readEventFrame(): Pair<Int, ByteArray> {
    val opcode = readUnsignedByte() and 15
    val length = when (val initial = readUnsignedByte()) { 126 -> readUnsignedShort(); else -> initial }
    val payload = ByteArray(length)
    readFully(payload)
    return opcode to payload
}

internal fun withEventStream(port: Int, ticket: String, action: (Socket, DataInputStream) -> Unit) {
    Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
        socket.soTimeout = 8000
        val headers = listOf("GET /events?" + ticket + " HTTP/1.1", "Host: localhost", "Connection: Upgrade", "Upgrade: websocket",
            "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: " + java.util.Base64.getEncoder().encodeToString(ByteArray(16)), "", "").joinToString("\r\n")
        socket.getOutputStream().write(headers.toByteArray())
        val input = DataInputStream(socket.getInputStream())
        val response = StringBuilder()
        while (!response.endsWith("\r\n\r\n")) response.append(input.readUnsignedByte().toChar())
        assertTrue(response.startsWith("HTTP/1.1 101"))
        assertEquals(1, input.readEventFrame().first)
        action(socket, input)
    }
}

class LinkSocketTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val events = LinkEvents(System::currentTimeMillis, { count ->
        LinkState(1, "AWAKE", "day", "DARK", "clock.face", LinkVolume(0, true), LinkBrightness(60), null, LinkConnectionCount(count.toLong()))
    })
    private val server = HttpServer({ it.isLoopbackAddress }, { request ->
        if (request.target.startsWith("/events?")) events.upgrade(request, request.target.substringAfter('?')) else HttpResponse(200)
    }, bodyLimit = { _, _ -> 16 })
    private val port = server.start(0, loopback)

    @After fun stop() { events.stop(); server.stop() }

    private fun expectClose(code: Int, action: (Socket) -> Unit) {
        withEventStream(port, events.issue("test", 1).ticket) { socket, input ->
            action(socket)
            val (opcode, payload) = input.readEventFrame()
            assertEquals(8, opcode)
            assertEquals(code, ((payload[0].toInt() and 255) shl 8) or (payload[1].toInt() and 255))
        }
    }

    @Test fun missingClientMaskIsAProtocolError() = expectClose(1002) { it.getOutputStream().write(byteArrayOf(0x81.toByte(), 0)) }
    @Test fun serviceShutdownDeliversGoingAwayBeforeClosingTcp() = expectClose(1001) { events.stop(); server.stop() }
    @Test fun revocationDeliversTheDocumentedCode() = expectClose(4001) { events.revoke("test") }

    @Test fun quickPluginInstallDeliversBothProgressEventsInOrder() {
        withEventStream(port, events.issue("owner", 1).ticket) { _, input ->
            val states = listOf("installing", "installed")
            for (state in states) {
                events.mediaEvent(LinkPluginProgress("plugin", "radio", state).toJson(), setOf("owner"))
            }
            val received = mutableListOf<String>()
            while (received.size < states.size) {
                val (opcode, payload) = input.readEventFrame()
                assertEquals(1, opcode)
                val event = org.json.JSONObject(String(payload, Charsets.UTF_8))
                if (event.getString("type") == "plugin") received += event.getString("state")
            }
            assertEquals(states, received)
        }
    }

    @Test fun partialRequestTimesOutAndNextConnectionStillWorks() {
        Socket(loopback, port).use { socket ->
            socket.soTimeout = 8000
            socket.getOutputStream().write("GET / HTTP/1.1\r\n".toByteArray())
            assertEquals(-1, socket.getInputStream().read())
        }
        Socket(loopback, port).use { socket ->
            socket.soTimeout = 3000
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
            assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 200"))
        }
    }
}
