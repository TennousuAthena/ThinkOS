package moe.kiwi.thinkos.net

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Resilient plugin HTTP transport backed by a shared OkHttp connection pool.
 *
 * Stability layers (all strictly subordinate to [LocalNetworkPolicy] and caller deadlines):
 *  - Persistent keep-alive TCP/TLS connection pool (eliminates per-request handshake failures & latency)
 *  - Bounded positive DNS cache (30s) with stale-on-transient-failure fallback (5m), cleared on network change
 *  - Multi-IP failover across all validated resolved addresses + brief dead-IP deprioritization
 *  - Bounded transient transport retry (up to 2 retries) for idempotent GET requests within remaining deadline
 *  - Connected-socket peer-address verification on every cleartext hop (even on reused pooled sockets)
 */
internal object PluginHttp {
    private val resolver = Executors.newFixedThreadPool(2) { task -> Thread(task, "ThinkOS-DNS").apply { isDaemon = true } }
    private const val MAX_BODY = 1024 * 1024
    private const val DEFAULT_HOP_TIMEOUT_MS = 3_000L
    private const val DNS_FRESH_NS = 30_000_000_000L          // 30s positive cache
    private const val DNS_STALE_NS = 300_000_000_000L         // 5m stale fallback on transient DNS failure
    private const val DNS_CACHE_MAX = 64
    private const val DEAD_IP_COOLDOWN_NS = 60_000_000_000L   // 60s deprioritization for failed IPs
    private const val DEAD_IP_MAX = 64
    private const val MAX_GET_RETRIES = 2
    private const val MIN_RETRY_BUDGET_MS = 200L
    private val FORBIDDEN_HEADERS = setOf("host", "connection", "content-length", "accept-encoding")
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    private data class DnsEntry(val addresses: List<InetAddress>, val resolvedAtNanos: Long)
    private data class LookupScope(
        val cleartext: Boolean,
        val remainingMillis: () -> Int,
        val lookupFn: (String) -> Array<InetAddress>,
        val clockNanos: () -> Long,
        var lastAddress: InetAddress? = null,
        var resolvedCount: Int = 1,
    )

    private val dnsCache = ConcurrentHashMap<String, DnsEntry>()
    private val deadIps = ConcurrentHashMap<String, Long>()
    private val currentScope = ThreadLocal<LookupScope?>()

    private class PolicyViolation(cause: IllegalArgumentException) : IOException(cause.message, cause)

    private val poolDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val scope = currentScope.get()
            val now = scope?.clockNanos?.invoke() ?: System.nanoTime()
            val key = hostname.lowercase()
            val cached = dnsCache[key]
            val addresses = if (cached != null && now - cached.resolvedAtNanos <= DNS_FRESH_NS) {
                cached.addresses
            } else {
                try {
                    val timeoutMs = (scope?.remainingMillis?.invoke() ?: DEFAULT_HOP_TIMEOUT_MS.toInt()).toLong()
                    val fn = scope?.lookupFn ?: InetAddress::getAllByName
                    val resolved = resolveBounded(hostname, timeoutMs, fn)
                    if (resolved.isEmpty()) throw UnknownHostException("Empty DNS response for $hostname")
                    cacheDns(key, resolved, now)
                    resolved
                } catch (error: Exception) {
                    if (error is InterruptedIOException) throw error
                    if (cached != null && now - cached.resolvedAtNanos <= DNS_STALE_NS) {
                        cached.addresses
                    } else {
                        when (error) {
                            is UnknownHostException -> throw error
                            is IOException -> throw error
                            else -> throw UnknownHostException("DNS lookup failed for $hostname: ${error.message}").apply { initCause(error) }
                        }
                    }
                }
            }
            if (scope?.cleartext == true) {
                try {
                    LocalNetworkPolicy.requirePrivate(addresses.toTypedArray())
                } catch (e: IllegalArgumentException) {
                    throw PolicyViolation(e)
                }
            }
            if (scope != null) scope.resolvedCount = addresses.size
            return orderHealthyFirst(addresses, now)
        }
    }

    private val baseClientDelegate = lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 60, TimeUnit.SECONDS))
            .dns(poolDns)
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .connectTimeout(DEFAULT_HOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(DEFAULT_HOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(DEFAULT_HOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val scope = currentScope.get()
                val peer = chain.connection()?.socket()?.inetAddress
                if (scope != null) scope.lastAddress = peer
                if (!request.url.isHttps) {
                    try {
                        require(peer != null) { "Cleartext connection has no resolved address" }
                        LocalNetworkPolicy.requirePrivate(arrayOf(peer))
                    } catch (e: IllegalArgumentException) {
                        throw PolicyViolation(e)
                    }
                }
                chain.proceed(request)
            }
            .eventListener(object : okhttp3.EventListener() {
                override fun connectFailed(
                    call: okhttp3.Call,
                    inetSocketAddress: java.net.InetSocketAddress,
                    proxy: Proxy,
                    protocol: okhttp3.Protocol?,
                    ioe: IOException,
                ) {
                    val now = currentScope.get()?.clockNanos?.invoke() ?: System.nanoTime()
                    markFailedIp(inetSocketAddress.address, now)
                }
            })
            .build()
    }
    private val baseClient: OkHttpClient get() = baseClientDelegate.value

    private fun resolveBounded(hostname: String, timeoutMs: Long, lookupFn: (String) -> Array<InetAddress>): List<InetAddress> {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("HTTP cancelled")
        val job = resolver.submit<Array<InetAddress>> { lookupFn(hostname) }
        return try {
            job.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS).toList()
        } catch (e: TimeoutException) {
            throw SocketTimeoutException("DNS timeout")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("HTTP cancelled")
        } catch (e: java.util.concurrent.ExecutionException) {
            when (val cause = e.cause) {
                is IOException -> throw cause
                is Exception -> throw cause
                else -> throw UnknownHostException("DNS failure for $hostname")
            }
        } finally {
            job.cancel(true)
        }
    }

    private fun cacheDns(key: String, addresses: List<InetAddress>, now: Long) {
        if (dnsCache.size >= DNS_CACHE_MAX && !dnsCache.containsKey(key)) {
            val oldest = dnsCache.entries.minByOrNull { it.value.resolvedAtNanos }?.key
            if (oldest != null) dnsCache.remove(oldest)
        }
        dnsCache[key] = DnsEntry(addresses, now)
    }

    private fun markFailedIp(address: InetAddress?, now: Long) {
        val host = address?.hostAddress ?: return
        if (deadIps.size >= DEAD_IP_MAX && !deadIps.containsKey(host)) {
            val oldest = deadIps.entries.minByOrNull { it.value }?.key
            if (oldest != null) deadIps.remove(oldest)
        }
        deadIps[host] = now
    }

    private fun clearFailedIp(address: InetAddress?) {
        val host = address?.hostAddress ?: return
        deadIps.remove(host)
    }

    private fun orderHealthyFirst(addresses: List<InetAddress>, now: Long): List<InetAddress> {
        if (addresses.size <= 1 || deadIps.isEmpty()) return addresses
        val healthy = ArrayList<InetAddress>(addresses.size)
        val cooled = ArrayList<InetAddress>()
        for (addr in addresses) {
            val host = addr.hostAddress
            val failedAt = if (host != null) deadIps[host] else null
            if (failedAt != null && now - failedAt < DEAD_IP_COOLDOWN_NS) cooled.add(addr)
            else {
                if (failedAt != null && host != null) deadIps.remove(host)
                healthy.add(addr)
            }
        }
        if (cooled.isEmpty()) return addresses
        healthy.addAll(cooled)
        return healthy
    }

    /** Evict pooled connections and clear DNS/failure caches on network transition or shutdown. */
    fun onNetworkChanged() {
        dnsCache.clear()
        deadIps.clear()
        if (baseClientDelegate.isInitialized()) baseClient.connectionPool.evictAll()
    }

    /** Test-only reset for deterministic isolation. */
    internal fun resetCachesForTest() = onNetworkChanged()

    fun timeout(options: Map<*, *>?): Long? = (options?.get("timeout_ms") as? Number)?.toLong()?.also {
        require(it in 500..10_000) { "Invalid HTTP timeout" }
    }

    private fun sameOrigin(a: URI, b: URI): Boolean {
        fun port(u: URI) = if (u.port != -1) u.port else if (u.scheme == "https") 443 else 80
        return a.scheme == b.scheme && a.host.equals(b.host, ignoreCase = true) && port(a) == port(b)
    }

    /** Called only on IO workers. HTTP cleartext is strictly gated to validated private addresses. */
    fun request(method: String, target: String, body: String?, options: Map<*, *>?): Map<String, Any?> =
        requestInternal(method, target, body, options, InetAddress::getAllByName, System::nanoTime)

    internal fun requestInternal(
        method: String,
        target: String,
        body: String?,
        options: Map<*, *>?,
        lookupFn: (String) -> Array<InetAddress>,
        clockNanos: () -> Long,
    ): Map<String, Any?> {
        val budget = timeout(options)
        val deadline = budget?.let { clockNanos() + TimeUnit.MILLISECONDS.toNanos(it) }
        fun remaining(): Int {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("HTTP cancelled")
            if (deadline == null) return DEFAULT_HOP_TIMEOUT_MS.toInt()
            val ms = TimeUnit.NANOSECONDS.toMillis(deadline - clockNanos())
            if (ms <= 0) throw SocketTimeoutException("HTTP deadline")
            return ms.coerceAtMost(DEFAULT_HOP_TIMEOUT_MS).toInt()
        }
        fun totalRemainingMillis(): Long {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("HTTP cancelled")
            if (deadline == null) return DEFAULT_HOP_TIMEOUT_MS * 2
            val ms = TimeUnit.NANOSECONDS.toMillis(deadline - clockNanos())
            if (ms <= 0) throw SocketTimeoutException("HTTP deadline")
            return ms
        }
        val limit = (options?.get("max_bytes") as? Number)?.toInt()?.also { require(it in 1..MAX_BODY) } ?: MAX_BODY
        val initial = URI(target)
        var uri = initial
        var verb = method
        var payload = body
        repeat(4) { redirect ->
            LocalNetworkPolicy.validate(uri)
            val httpUrl = uri.toASCIIString().toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid URL")
            val requestBuilder = Request.Builder()
                .url(httpUrl)
                .header("Accept-Encoding", "identity")
            var explicitContentType: String? = null
            if (sameOrigin(initial, uri)) (options?.get("headers") as? Map<*, *>)?.forEach { (name, value) ->
                require(name is String && value is String && name.lowercase() !in FORBIDDEN_HEADERS) { "Invalid request header" }
                if (name.equals("content-type", ignoreCase = true)) explicitContentType = value
                requestBuilder.header(name, value)
            }
            val requestBody = when {
                payload != null -> {
                    val bytes = payload!!.toByteArray(Charsets.UTF_8)
                    require(bytes.size <= MAX_BODY) { "HTTP request body exceeds 1MB" }
                    bytes.toRequestBody(explicitContentType?.toMediaTypeOrNull())
                }
                verb == "POST" || verb == "PUT" || verb == "PATCH" -> ByteArray(0).toRequestBody(null)
                else -> null
            }
            requestBuilder.method(verb, requestBody)
            val okRequest = requestBuilder.build()

            val hop = executeHopWithRetry(
                okRequest = okRequest,
                cleartext = uri.scheme == "http",
                canRetry = verb == "GET" && payload == null,
                limit = limit,
                remaining = ::remaining,
                totalRemaining = ::totalRemainingMillis,
                lookupFn = lookupFn,
                clockNanos = clockNanos,
            )
            if (hop.status in REDIRECT_CODES) {
                require(redirect < 3) { "Too many redirects" }
                val location = hop.location ?: error("Redirect missing Location")
                val next = uri.resolve(location)
                require(!(uri.scheme == "https" && next.scheme == "http")) { "HTTPS downgrade rejected" }
                require(options?.get("same_origin") != true || sameOrigin(initial, next)) { "Cross-origin redirect rejected" }
                require(payload == null || sameOrigin(uri, next) || hop.status in setOf(301, 302, 303)) { "Cross-origin request body rejected" }
                uri = next
                if (hop.status == 303 || hop.status in setOf(301, 302) && verb == "POST") { verb = "GET"; payload = null }
            } else {
                return mapOf(
                    "status" to hop.status.toLong(),
                    "headers" to hop.headers,
                    "body" to hop.body,
                )
            }
        }
        error("Too many redirects")
    }

    private data class HopResult(
        val status: Int,
        val location: String?,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun executeHopWithRetry(
        okRequest: Request,
        cleartext: Boolean,
        canRetry: Boolean,
        limit: Int,
        remaining: () -> Int,
        totalRemaining: () -> Long,
        lookupFn: (String) -> Array<InetAddress>,
        clockNanos: () -> Long,
    ): HopResult {
        val maxAttempts = if (canRetry) MAX_GET_RETRIES + 1 else 1
        var lastError: IOException? = null
        for (attempt in 0 until maxAttempts) {
            val rem = remaining()
            // Pre-validate cleartext DNS synchronously even when OkHttp could reuse a pooled socket.
            val scope = LookupScope(cleartext, remaining, lookupFn, clockNanos)
            val prevScope = currentScope.get()
            currentScope.set(scope)
            try {
                if (cleartext) poolDns.lookup(okRequest.url.host)
                val connectMs = if (scope.resolvedCount > 1) {
                    (rem / scope.resolvedCount.coerceAtMost(3)).coerceIn(300, 1200).toLong()
                } else {
                    rem.toLong()
                }
                val callClient = baseClient.newBuilder()
                    .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                    .readTimeout(rem.toLong(), TimeUnit.MILLISECONDS)
                    .writeTimeout(rem.toLong(), TimeUnit.MILLISECONDS)
                    .callTimeout(rem.toLong(), TimeUnit.MILLISECONDS)
                    .build()
                val call = callClient.newCall(okRequest)
                val hop = try {
                    call.execute().use { res ->
                        val status = res.code
                        if (status in REDIRECT_CODES) {
                            HopResult(status, res.header("Location"), emptyMap(), "")
                        } else {
                            val output = ByteArrayOutputStream()
                            res.body?.byteStream()?.use { stream ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    remaining()
                                    val count = stream.read(buffer)
                                    if (count < 0) break
                                    require(output.size() + count <= limit) { "HTTP response exceeds 1MB" }
                                    output.write(buffer, 0, count)
                                }
                            }
                            val headers = linkedMapOf<String, MutableList<String>>()
                            for (i in 0 until res.headers.size) {
                                headers.getOrPut(res.headers.name(i)) { mutableListOf() }.add(res.headers.value(i))
                            }
                            HopResult(
                                status = status,
                                location = null,
                                headers = headers.mapValues { it.value.joinToString(", ") },
                                body = output.toString("UTF-8"),
                            )
                        }
                    }
                } catch (e: IOException) {
                    call.cancel()
                    throw e
                }
                clearFailedIp(scope.lastAddress)
                return hop
            } catch (e: PolicyViolation) {
                throw (e.cause as? IllegalArgumentException) ?: IllegalArgumentException(e.message, e)
            } catch (e: IOException) {
                if (Thread.currentThread().isInterrupted || e.message == "HTTP cancelled" || e.message == "HTTP deadline") {
                    throw e
                }
                markFailedIp(scope.lastAddress, clockNanos())
                lastError = e
                val hasMoreAttempts = attempt + 1 < maxAttempts
                if (!hasMoreAttempts) throw e
                val left = try { totalRemaining() } catch (_: IOException) { throw e }
                if (left < MIN_RETRY_BUDGET_MS) throw e
                val backoff = ((60L shl attempt).coerceAtMost(200L)).coerceAtMost(left / 3)
                if (backoff > 0L) {
                    try {
                        Thread.sleep(backoff)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("HTTP cancelled")
                    }
                }
            } finally {
                if (prevScope == null) currentScope.remove() else currentScope.set(prevScope)
            }
        }
        throw lastError ?: IOException("HTTP request failed")
    }
}
