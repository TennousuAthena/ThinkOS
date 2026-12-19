package moe.kiwi.thinkos.net

import java.io.ByteArrayOutputStream
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.Collections
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal inline fun runNetworkTask(name: String, log: (String) -> Unit, action: () -> Unit) {
    try {
        action()
    } catch (failure: Throwable) {
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        runCatching { log(name + ": " + failure.javaClass.simpleName) }
    }
}

internal class HttpRequest(
    val method: String,
    val target: String,
    /** Header names in lower case. */
    val headers: Map<String, String>,
    val body: ByteArray,
    val remote: InetAddress,
    /** Set instead of [body] for targets the server was told to stream (`streamBody`): the handler reads it, never more than the declared length. */
    val stream: BodyStream? = null,
)

/**
 * The rest of a request body, cut off at the declared Content-Length. A peer that hangs up early surfaces as an [IOException]
 * (a short body must not look like a complete one); every read is bounded by the socket's idle timeout.
 */
internal class BodyStream(private val source: InputStream, length: Long) : InputStream() {
    var remaining: Long = length
        private set
    override fun read(): Int {
        if (remaining <= 0) return -1
        val value = source.read()
        if (value < 0) throw IOException("closed")
        remaining--
        return value
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return -1
        val count = source.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count < 0) throw IOException("closed")
        remaining -= count
        return count
    }
    override fun available(): Int = minOf(source.available().toLong(), remaining).toInt()
}

internal class HttpResponse(
    val status: Int,
    val headers: List<Pair<String, String>> = emptyList(),
    val body: ByteArray = ByteArray(0),
    /** Runs after the response has been written, e.g. the first event of a new subscription. */
    val afterSent: (() -> Unit)? = null,
    val upgrade: ((Socket, InputStream) -> Unit)? = null,
    val onWriteFinished: (() -> Unit)? = null,
    val stream: ((java.io.OutputStream) -> Unit)? = null,
) {
    companion object {
        fun text(status: Int, contentType: String, text: String) =
            HttpResponse(status, listOf("Content-Type" to contentType), text.toByteArray(Charsets.UTF_8))
    }
}

/**
 * The little HTTP/1.1 server UPnP needs: device description, SCPD documents, SOAP control and event subscriptions. One request
 * per connection, bounded everything (header 16 KiB, body 256 KiB, 5 s per read, 8 connections at a time) and only for peers
 * [accept] lets in. It does not know UPnP; [handler] does.
 */
internal class HttpServer(
    private val accept: (InetAddress) -> Boolean,
    private val handler: (HttpRequest) -> HttpResponse,
    private val log: (String) -> Unit = {},
    private val listener: () -> ServerSocket = ::ServerSocket,
    private val portAttempts: Int = 21,
    private val requestsPerConnection: Int = 1,
    private val bodyLimit: (String, String) -> Int = { _, _ -> MAX_BODY_BYTES },
    /** Targets whose body is handed to the handler as a [BodyStream] instead of being read into memory. They need a Content-Length of at most [streamLimit]. */
    private val streamBody: (String, String) -> Boolean = { _, _ -> false },
    private val streamLimit: Long = 0,
    /** How long a streamed body may stay silent before the connection is dropped. */
    private val streamIdleMillis: Int = 20_000,
    private val errorResponse: (Int) -> HttpResponse = { HttpResponse(it) },
    private val serverName: String = "Linux/3.18 UPnP/1.0 ThinkOS/1",
    private val preflight: (String, String, Map<String, String>) -> HttpResponse? = { _, _, _ -> null },
    private val reusableBodySize: Int = 0,
    private val threadPrefix: String = "ThinkOS-Cast",
) {
    private val chunks = java.util.ArrayDeque<ByteArray>()
    private var allocated = 0
    private fun borrow(size: Int): ByteArray {
        if (size == 0 || size != reusableBodySize) return ByteArray(size)
        return synchronized(chunks) {
            chunks.pollFirst() ?: run {
                if (allocated >= 2) throw HttpError(503)
                ByteArray(size).also { allocated++ }
            }
        }
    }
    private fun release(body: ByteArray) {
        if (reusableBodySize > 0 && body.size == reusableBodySize) synchronized(chunks) { chunks.addLast(body) }
    }
    private var server: ServerSocket? = null
    private var pool: ThreadPoolExecutor? = null
    private val clients = Collections.synchronizedSet(mutableSetOf<Socket>())

    /** Binds the first free port from [preferred] upwards (a fixed port keeps controllers' cached addresses valid) and returns it. */
    @Synchronized fun start(preferred: Int, bind: InetAddress? = null): Int {
        check(server == null) { "already running" }
        var failure: IOException? = null
        require(preferred in 0..65535 && portAttempts > 0)
        for (port in preferred..minOf(65535, preferred + portAttempts - 1)) {
            val socket = listener()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(bind, port), 16)
                server = socket
                break
            } catch (error: IOException) { runCatching { socket.close() }; failure = error }
        }
        val socket = server ?: throw failure ?: IOException("no free port")
        val executor = ThreadPoolExecutor(0, MAX_CONNECTIONS, 10, TimeUnit.SECONDS, SynchronousQueue()) { task ->
            Thread(task, "$threadPrefix-Http").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
        }
        pool = executor
        Thread({ runNetworkTask("accept", log) { loop(socket, executor) } }, "$threadPrefix-Accept").apply {
            isDaemon = true; priority = Thread.NORM_PRIORITY - 1; start()
        }
        return socket.localPort
    }

    @Synchronized fun stop() {
        runCatching { server?.close() }
        synchronized(clients) { clients.forEach { runCatching { it.close() } }; clients.clear() }
        pool?.shutdownNow()
        server = null; pool = null
    }

    private fun loop(socket: ServerSocket, executor: ThreadPoolExecutor) {
        while (!socket.isClosed) {
            val client = try { socket.accept() } catch (error: IOException) {
                if (!socket.isClosed) log("accept failed: " + error.javaClass.simpleName)
                return
            }
            var submitted = false
            runNetworkTask("accept client", log) {
                try {
                    if (accept(client.inetAddress) && synchronized(clients) { !socket.isClosed && clients.add(client) }) {
                        executor.execute { try { serve(client) } finally { clients.remove(client) } }
                        submitted = true
                    }
                } catch (_: RejectedExecutionException) {
                    return@runNetworkTask
                } finally {
                    if (!submitted) { clients.remove(client); runCatching { client.close() } }
                }
            }
        }
    }

    private fun serve(client: Socket): Unit = runNetworkTask("HTTP connection", log) {
        client.use { socket ->
            try {
                socket.soTimeout = READ_TIMEOUT_MILLIS
                socket.tcpNoDelay = true
                if (socket is javax.net.ssl.SSLSocket) socket.startHandshake()
                val buffer = BufferedInputStream(socket.getInputStream())
                repeat(requestsPerConnection) { index ->
                    socket.soTimeout = if (index == 0) READ_TIMEOUT_MILLIS else 15000
                    val first = buffer.read()
                    if (first < 0) return@use
                    socket.soTimeout = READ_TIMEOUT_MILLIS
                    val request = read(socket, buffer, first)
                    try {
                        val response = try { handler(request) } catch (error: Exception) {
                            log("handler failed: ${error.javaClass.simpleName}")
                            errorResponse(500)
                        }
                        val keep = request.stream == null && index + 1 < requestsPerConnection && !request.headers["connection"].orEmpty()
                            .split(',').any { it.trim().equals("close", true) }
                        try { write(socket, request, response, keep) } finally { response.onWriteFinished?.invoke() }
                        response.afterSent?.invoke()
                        response.upgrade?.let { it(socket, buffer); return@use }
                        // A streamed body the handler left unread would make the close reset the connection over the response.
                        if (request.stream?.remaining?.let { it > 0 } == true) { lingeringClose(socket); return@use }
                        if (!keep) return@use
                    } finally {
                        if ("transfer-encoding" !in request.headers) release(request.body)
                    }
                }
            } catch (error: RejectedRequest) {
                runCatching { write(socket, null, error.response, false); lingeringClose(socket) }
            } catch (error: HttpError) {
                runCatching { write(socket, null, errorResponse(error.status), false); lingeringClose(socket) }
            } catch (error: SocketTimeoutException) {
                // A peer that stops talking is dropped without an answer.
            } catch (error: IOException) {
                // Reset by the peer.
            }
        }
    }

    private class HttpError(val status: Int) : Exception()
    private class RejectedRequest(val response: HttpResponse) : Exception()

    /**
     * After an early error the peer may still be sending. Closing with unread data makes TCP reset the connection, and the
     * reset can overtake the error response; so finish the response, then drain what is left (a little) before closing.
     */
    private fun lingeringClose(socket: Socket) {
        socket.shutdownOutput()
        socket.soTimeout = 300
        val buffer = ByteArray(1024)
        var total = 0
        try { while (total < 16 * 1024) { val n = socket.getInputStream().read(buffer); if (n < 0) break; total += n } } catch (error: IOException) { }
    }

    private fun read(socket: Socket, buffer: InputStream, firstByte: Int): HttpRequest {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READ_TIMEOUT_MILLIS.toLong())
        val input = object : InputStream() {
            private fun remaining() {
                val nanos = deadline - System.nanoTime()
                if (nanos <= 0) throw SocketTimeoutException()
                if (buffer.available() == 0) socket.soTimeout = TimeUnit.NANOSECONDS.toMillis(nanos).toInt().coerceAtLeast(1)
            }
            override fun read(): Int { remaining(); return buffer.read() }
            override fun read(data: ByteArray, offset: Int, length: Int): Int { remaining(); return buffer.read(data, offset, length) }
        }
        val head = ByteArrayOutputStream()
        head.write(firstByte)
        var matched = 0
        while (matched < 4) {
            val b = input.read()
            if (b < 0) throw IOException("closed")
            head.write(b)
            if (head.size() > MAX_HEADER_BYTES) throw HttpError(431)
            matched = if (b == "\r\n\r\n"[matched].code) matched + 1 else if (b == '\r'.code) 1 else 0
        }
        val lines = head.toString(Charsets.ISO_8859_1.name()).split("\r\n").filter { it.isNotEmpty() }
        val first = lines.firstOrNull()?.split(' ') ?: throw HttpError(400)
        if (first.size != 3 || first[2] !in setOf("HTTP/1.0", "HTTP/1.1")) throw HttpError(400)
        val headers = linkedMapOf<String, String>()
        val method = first[0].uppercase(Locale.ROOT)
        val streaming = streamBody(method, first[1])
        val limit: Long = if (streaming) streamLimit else bodyLimit(method, first[1]).toLong()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) throw HttpError(400)
            val name = line.substring(0, colon).lowercase(Locale.ROOT)
            val value = line.substring(colon + 1).trim()
            if (name == "content-length" && value.toLongOrNull()?.let { it > limit } == true) throw HttpError(413)
            if (!name.matches(HEADER_NAME) || (name in SINGLETON && name in headers)) throw HttpError(400)
            headers[name] = value
        }
        val transfer = headers["transfer-encoding"]?.lowercase(Locale.ROOT)
        if (transfer != null && (transfer != "chunked" || "content-length" in headers)) throw HttpError(400)
        val length = headers["content-length"]?.let { value ->
            if (value.isEmpty() || value.any { it !in '0'..'9' }) throw HttpError(400)
            value.toLongOrNull() ?: throw HttpError(413)
        } ?: 0L
        if (length > limit) throw HttpError(413)
        // A streamed body must say how long it is: nothing else bounds what a peer may push at the disk.
        if (streaming && (transfer != null || "content-length" !in headers)) throw HttpError(411)
        preflight(method, first[1], headers)?.let { throw RejectedRequest(it) }
        if (headers["expect"]?.lowercase(Locale.ROOT) == "100-continue") {
            socket.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); socket.getOutputStream().flush()
        }
        if (streaming) {
            // The head is done: from here the handler pulls the body at the pace of the disk, and only silence is timed.
            socket.soTimeout = streamIdleMillis
            return HttpRequest(method, first[1], headers, ByteArray(0), socket.inetAddress, BodyStream(buffer, length))
        }
        val body = when {
            transfer == "chunked" -> chunked(input, limit.toInt())
            else -> {
                borrow(length.toInt()).also { bytes ->
                    try {
                        readFully(input, bytes)
                    } catch (error: Exception) {
                        release(bytes)
                        throw error
                    }
                }
            }
        }
        return HttpRequest(method, first[1], headers, body, socket.inetAddress)
    }

    private fun readFully(input: InputStream, into: ByteArray) {
        var read = 0
        while (read < into.size) {
            val n = input.read(into, read, into.size - read)
            if (n < 0) throw IOException("closed")
            read += n
        }
    }

    private fun chunked(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) throw IOException("closed")
                if (b == '\n'.code) break
                if (b != '\r'.code) line.append(b.toChar())
                if (line.length > 16) throw HttpError(400)
            }
            val size = line.toString().substringBefore(';').trim().toIntOrNull(16) ?: throw HttpError(400)
            if (size == 0) break
            if (size < 0) throw HttpError(400)
            if (size > limit - out.size()) throw HttpError(413)
            val chunk = ByteArray(size)
            readFully(input, chunk)
            out.write(chunk)
            if (input.read() != '\r'.code || input.read() != '\n'.code) throw HttpError(400)
        }
        var trailerBytes = 0
        while (true) {
            var length = 0
            while (true) {
                val b = input.read()
                if (b < 0) throw IOException("closed")
                if (++trailerBytes > MAX_HEADER_BYTES) throw HttpError(431)
                if (b == '\n'.code) break
                if (b != '\r'.code) length++
            }
            if (length == 0) return out.toByteArray()
        }
    }

    private fun write(socket: Socket, request: HttpRequest?, response: HttpResponse, keep: Boolean) {
        val reason = REASONS[response.status] ?: "OK"
        val out = ByteArrayOutputStream()
        out.write("HTTP/1.1 ${response.status} $reason\r\n".toByteArray())
        val names = response.headers.map { it.first.lowercase(Locale.ROOT) }.toSet()
        for ((name, value) in response.headers) out.write("$name: $value\r\n".toByteArray(Charsets.ISO_8859_1))
        if ("server" !in names) out.write("Server: $serverName\r\n".toByteArray())
        if ("content-length" !in names && response.upgrade == null) out.write("Content-Length: ${response.body.size}\r\n".toByteArray())
        val connection = if (response.upgrade != null) "Upgrade" else if (keep) "keep-alive" else "close"
        out.write("Connection: $connection\r\n\r\n".toByteArray())
        val output = socket.getOutputStream()
        output.write(out.toByteArray())
        if (request?.method != "HEAD") {
            if (response.stream != null) response.stream.invoke(output) else output.write(response.body)
        }
        output.flush()
    }

    companion object {
        const val MAX_CONNECTIONS = 8
        private val HEADER_NAME = Regex("[a-z0-9!#$%&'*+.^_|`~-]+")
        private val SINGLETON = setOf("content-length", "transfer-encoding", "authorization", "host", "x-link-proto", "sec-websocket-key")
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 256 * 1024
        private const val READ_TIMEOUT_MILLIS = 5_000
        private val REASONS = mapOf(100 to "Continue", 101 to "Switching Protocols", 200 to "OK", 204 to "No Content", 304 to "Not Modified", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 408 to "Request Timeout", 409 to "Conflict", 411 to "Length Required", 422 to "Unprocessable Entity", 423 to "Locked", 429 to "Too Many Requests", 503 to "Service Unavailable",
            412 to "Precondition Failed", 413 to "Payload Too Large", 428 to "Precondition Required", 431 to "Request Header Fields Too Large", 500 to "Internal Server Error",
            501 to "Not Implemented")
    }
}
