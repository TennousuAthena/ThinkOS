package moe.kiwi.thinkos.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Verifies PluginHttp connection-stability guarantees without weakening LocalNetworkPolicy or deadlines:
 *  - Keep-alive connection reuse across sequential requests
 *  - Automatic recovery on transient socket drops / truncated bodies for idempotent GET
 *  - Non-idempotent POST never retried on transport failure
 *  - Bounded DNS cache + stale fallback during transient DNS failure, cleared on onNetworkChanged()
 *  - Multi-IP failover across validated private addresses
 *  - Policy rejections fail fast without retry
 */
class PluginHttpStabilityTest {
    @Before fun resetBefore() { PluginHttp.resetCachesForTest() }
    @After fun resetAfter() { PluginHttp.resetCachesForTest() }

    @Test fun keepAliveReusesSingleTcpConnectionAcrossRequests() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val accepted = AtomicInteger(0)
            val worker = thread(isDaemon = true) {
                server.soTimeout = 4000
                server.accept().use { socket ->
                    accepted.incrementAndGet()
                    socket.soTimeout = 3000
                    val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val out = socket.getOutputStream()
                    repeat(5) { idx ->
                        val line = reader.readLine() ?: return@use
                        while (true) {
                            val header = reader.readLine() ?: return@use
                            if (header.isEmpty()) break
                        }
                        val body = "ok-$idx:${line.split(' ')[1]}".toByteArray(Charsets.UTF_8)
                        out.write(("HTTP/1.1 200 OK\r\nConnection: keep-alive\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        out.write(body)
                        out.flush()
                    }
                }
            }
            val base = "http://127.0.0.1:${server.localPort}"
            repeat(5) { idx ->
                val res = PluginHttp.request("GET", "$base/item/$idx", null, mapOf("timeout_ms" to 3000))
                assertEquals(200L, res["status"])
                assertEquals("ok-$idx:/item/$idx", res["body"])
            }
            worker.join(3000)
            assertEquals("Expected all 5 requests to reuse 1 TCP socket", 1, accepted.get())
        }
    }

    @Test fun idempotentGetRecoversFromTransientDropsAndTruncatedBody() {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val attempts = AtomicInteger(0)
            val worker = thread(isDaemon = true) {
                server.soTimeout = 4000
                repeat(3) {
                    server.accept().use { socket ->
                        val n = attempts.incrementAndGet()
                        socket.soTimeout = 2000
                        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        reader.readLine()
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val out = socket.getOutputStream()
                        when (n) {
                            1 -> {
                                // Immediate abrupt close before status line
                            }
                            2 -> {
                                // Truncated body mid-stream (advertises 20 bytes, sends 3 then closes)
                                out.write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 20\r\n\r\nabc".toByteArray(Charsets.US_ASCII))
                                out.flush()
                            }
                            else -> {
                                val body = "recovered".toByteArray(Charsets.UTF_8)
                                out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                out.write(body)
                                out.flush()
                            }
                        }
                    }
                }
            }
            val res = PluginHttp.request("GET", "http://127.0.0.1:${server.localPort}/flaky", null, mapOf("timeout_ms" to 5000))
            assertEquals(200L, res["status"])
            assertEquals("recovered", res["body"])
            worker.join(3000)
            assertEquals(3, attempts.get())
        }
    }

    @Test fun postIsNeverRetriedAfterTransportDrop() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val attempts = AtomicInteger(0)
            val worker = thread(isDaemon = true) {
                server.soTimeout = 2000
                runCatching {
                    server.accept().use { socket ->
                        attempts.incrementAndGet()
                        socket.getInputStream().read()
                    }
                }
            }
            val failed = runCatching {
                PluginHttp.request("POST", "http://127.0.0.1:${server.localPort}/submit", """{"x":1}""", mapOf("timeout_ms" to 2000))
            }
            assertTrue("Expected IOException on dropped POST", failed.exceptionOrNull() is IOException)
            worker.join(2000)
            assertEquals("Non-idempotent POST must not retry", 1, attempts.get())
        }
    }

    @Test fun dnsCacheAndStaleFallbackSurviveTransientDnsOutageAndClearOnNetworkChange() {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true) {
                server.soTimeout = 4000
                repeat(3) {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        reader.readLine()
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val body = "dns-ok".toByteArray(Charsets.UTF_8)
                        socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().write(body)
                    }
                }
            }
            val now = AtomicLong(1_000_000_000L)
            val dnsCalls = AtomicInteger(0)
            val failDns = AtomicInteger(0)
            val resolver: (String) -> Array<InetAddress> = { host ->
                dnsCalls.incrementAndGet()
                if (failDns.get() > 0) throw UnknownHostException("transient dns failure: $host")
                arrayOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
            }
            val url = "http://lan-sensor.local:${server.localPort}/status"

            // 1. Cold lookup populates cache.
            assertEquals("dns-ok", PluginHttp.requestInternal("GET", url, null, null, resolver, now::get)["body"])
            assertEquals(1, dnsCalls.get())

            // 2. Within 30s TTL: served from DNS cache without invoking resolver.
            now.addAndGet(TimeUnit.SECONDS.toNanos(10))
            assertEquals("dns-ok", PluginHttp.requestInternal("GET", url, null, null, resolver, now::get)["body"])
            assertEquals(1, dnsCalls.get())

            // 3. Past 30s TTL but within 5m stale window: live DNS fails, stale cache saves the request.
            now.addAndGet(TimeUnit.SECONDS.toNanos(40))
            failDns.set(1)
            assertEquals("dns-ok", PluginHttp.requestInternal("GET", url, null, null, resolver, now::get)["body"])
            assertTrue("Should have attempted live refresh before stale fallback", dnsCalls.get() >= 2)

            // 4. After network change: cache cleared, failing DNS now fails cleanly (no cross-network stale IP).
            PluginHttp.onNetworkChanged()
            val afterChange = runCatching {
                PluginHttp.requestInternal("GET", url, null, mapOf("timeout_ms" to 1000), resolver, now::get)
            }
            assertTrue(afterChange.exceptionOrNull() is IOException)
            worker.join(3000)
        }
    }

    @Test fun multiIpFailoverTriesSecondaryValidatedPrivateAddressAndDeprioritizesDeadIp() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true) {
                server.soTimeout = 5000
                repeat(2) {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        reader.readLine()
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val body = "secondary-ok".toByteArray(Charsets.UTF_8)
                        socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().write(body)
                    }
                }
            }
            // First address (::1 or 127.0.0.2) is not listening on server.localPort; 127.0.0.1 is live.
            // Even when 127.0.0.2 blackholes SYN on macOS, bounded per-IP connectTimeout fails over to 127.0.0.1,
            // and the second call hits 127.0.0.1 directly because 127.0.0.2 was deprioritized.
            val resolver: (String) -> Array<InetAddress> = { host ->
                arrayOf(
                    InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 2)),
                    InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)),
                )
            }
            val url = "http://dual-home.local:${server.localPort}/ping"
            val first = PluginHttp.requestInternal("GET", url, null, mapOf("timeout_ms" to 4000), resolver, System::nanoTime)
            assertEquals(200L, first["status"])
            assertEquals("secondary-ok", first["body"])

            val t0 = System.nanoTime()
            val second = PluginHttp.requestInternal("GET", url, null, mapOf("timeout_ms" to 4000), resolver, System::nanoTime)
            val secondMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertEquals(200L, second["status"])
            assertEquals("secondary-ok", second["body"])
            assertTrue("Expected dead IP to be deprioritized (<500ms), took ${secondMs}ms", secondMs < 500)
            worker.join(3000)
        }
    }

    @Test fun cleartextPublicIpRejectedImmediatelyWithoutRetry() {
        val dnsCalls = AtomicInteger(0)
        val resolver: (String) -> Array<InetAddress> = { host ->
            dnsCalls.incrementAndGet()
            arrayOf(InetAddress.getByAddress(host, byteArrayOf(8, 8, 8, 8)))
        }
        val result = runCatching {
            PluginHttp.requestInternal("GET", "http://public.example/secret", null, mapOf("timeout_ms" to 2000), resolver, System::nanoTime)
        }
        assertTrue("Expected IllegalArgumentException policy rejection", result.exceptionOrNull() is IllegalArgumentException)
        assertEquals("Policy violation must not trigger retries", 1, dnsCalls.get())
    }
}
