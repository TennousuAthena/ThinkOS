package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.net.HttpRequest
import moe.kiwi.thinkos.net.HttpResponse
import moe.kiwi.thinkos.update.UpdateJson
import org.json.JSONObject
import java.net.URLDecoder

internal class LinkApi(
    private val accounts: LinkAccounts,
    private val pairing: LinkPairing,
    private val events: LinkEvents,
    private val hello: () -> LinkHello,
    private val device: () -> LinkDevice,
    private val state: () -> LinkState,
    private val command: (LinkCommand) -> Unit,
    private val art: () -> Art?,
    private val lastRemoved: () -> Unit,
    private val now: () -> Long,
    private val files: ((HttpRequest, String, LinkClient) -> HttpResponse)? = null,
    private val extendedCommand: ((LinkCommand, LinkClient) -> Boolean)? = null,
    private val settings: ((HttpRequest, String, LinkClient) -> HttpResponse)? = null,
    private val management: ((HttpRequest, String) -> HttpResponse)? = null,
    private val log: (String) -> Unit = {},
    private val deck: ((HttpRequest) -> HttpResponse)? = null,
) {
    data class Art(val revision: Long, val type: String, val bytes: ByteArray)
    private data class Bucket(var since: Long, var tokens: Double)
    private val pairingRates = mutableMapOf<String, Bucket>()
    private val clientRates = mutableMapOf<String, Bucket>()
    private val authority = Any()

    private fun rate(rates: MutableMap<String, Bucket>, key: String, perSecond: Int, burst: Int) = synchronized(rates) {
        val stamp = now()
        if (key !in rates && rates.size >= 128) {
            rates.entries.removeAll { stamp-it.value.since > 60000 }
            if (rates.size >= 128) throw LinkFault(429, "rate_limited")
        }
        val budget = rates.getOrPut(key) { Bucket(stamp, burst.toDouble()) }
        budget.tokens = minOf(burst.toDouble(), budget.tokens + (stamp-budget.since)*perSecond/1000.0)
        budget.since = stamp
        if (budget.tokens < 1) throw LinkFault(429, "rate_limited", kotlin.math.ceil((1-budget.tokens)*1000/perSecond).toLong())
        budget.tokens -= 1
    }

    fun handle(request: HttpRequest): HttpResponse = try { dispatch(request) } catch (failure: Exception) {
        val cause = if (failure is java.nio.file.DirectoryIteratorException) failure.cause else failure
        val fault = when (cause) {
            is LinkFault -> cause
            is IllegalArgumentException, is org.json.JSONException, is java.nio.charset.CharacterCodingException -> LinkFault(400, "bad_request")
            is java.nio.file.NoSuchFileException -> LinkFault(404, "not_found")
            is java.nio.file.AccessDeniedException, is java.nio.file.ReadOnlyFileSystemException, is SecurityException -> LinkFault(403, "forbidden")
            is InterruptedException -> { Thread.currentThread().interrupt(); LinkFault(503, "unavailable") }
            is java.util.concurrent.RejectedExecutionException -> LinkFault(503, "unavailable")
            else -> LinkFault(500, "internal")
        }
        log(fault.code)
        error(fault)
    }

    private fun dispatch(request: HttpRequest): HttpResponse {
        val path = request.target.substringBefore('?')
        val route = path.removePrefix(PREFIX).split('/').joinToString("/") { part ->
            component(part).also { require('/' !in it) }
        }
        val method = request.method
        if (path == PREFIX + "hello" && method == "GET") return json(hello().toJson())
        if (path.startsWith(PREFIX + "pair/")) {
            version(request)
            accounts.checkLock()
            rate(pairingRates, request.remote.hostAddress.orEmpty(), LinkLimits.pairRequestsPerSecond, LinkLimits.pairRequestsPerSecond)
            if (method != "POST") throw LinkFault(404, "not_found")
            val data = body(request)
            return when (route) {
                "pair/qr" -> json(pairing.qr(LinkQrRequest.fromJson(data)).toJson())
                "pair/sas/start" -> json(pairing.start(LinkSasStart.fromJson(data)).toJson())
                "pair/sas/reveal" -> { pairing.reveal(LinkSasReveal.fromJson(data)); json(JSONObject()) }
                "pair/sas/cancel" -> { pairing.cancel(LinkPairingRef.fromJson(data).pairingId); json(JSONObject()) }
                "pair/sas/confirm" -> json(pairing.confirm(LinkPairingRef.fromJson(data).pairingId).toJson())
                else -> throw LinkFault(404, "not_found")
            }
        }
        if (path == PREFIX + "events" && method == "GET") {
            val key = query(request.target)["ticket"].orEmpty()
            return events.upgrade(request, key)
        }
        val group = route.substringBefore('/')
        if (path.startsWith(PREFIX) && (group in LinkFilesApi.groups || group in LinkSettingsApi.groups || route == "deck" || LinkManagement.handles(method, route))) {
            val client = synchronized(authority) {
                val authorized = accounts.authorize(request.headers["authorization"])
                version(request); owner(authorized)
                rate(clientRates, authorized.clientId, LinkLimits.requestsPerSecond, LinkLimits.requestBurst)
                authorized
            }
            if (LinkManagement.handles(method, route)) return management?.invoke(request, route) ?: throw LinkFault(404, "not_found")
            if (route == "deck") return deck?.invoke(request) ?: throw LinkFault(404, "not_found")
            val handler = if (group in LinkSettingsApi.groups) settings else files
            return handler?.invoke(request, route, client) ?: throw LinkFault(404, "not_found")
        }
        return synchronized(authority) {
            val client = accounts.authorize(request.headers["authorization"])
            val requestVersion = version(request)
            rate(clientRates, client.clientId, LinkLimits.requestsPerSecond, LinkLimits.requestBurst)
            if (!path.startsWith(PREFIX)) throw LinkFault(404, "not_found")
            when {
                route == "device" && method == "GET" -> json(device().toJson())
                route == "state" && method == "GET" -> json(state().toJson())
                route == "events/ticket" && method == "POST" -> json(events.issue(client.clientId, requestVersion).toJson())
                route == "commands" && method == "POST" -> {
                    val parsed = try { LinkCommand.fromJson(body(request)) } catch (invalid: Exception) { throw LinkFault(400, "invalid_args") }
                    try { if (extendedCommand?.invoke(parsed, client) != true) command(parsed) }
                    catch (error: IllegalArgumentException) { throw LinkFault(400, "invalid_args") }
                    catch (error: org.json.JSONException) { throw LinkFault(400, "invalid_args") }
                    json(LinkCommandResult(true).toJson())
                }
                route == "media/art" && method == "GET" -> {
                    val image = art() ?: throw LinkFault(404, "not_found")
                    val etag = "\"" + image.revision + "\""
                    val headers = listOf("ETag" to etag, "Content-Type" to image.type, "Cache-Control" to "private, no-cache")
                    if (request.headers["if-none-match"] == etag) HttpResponse(304, headers) else HttpResponse(200, headers, image.bytes)
                }
                route == "clients" && method == "GET" -> {
                    owner(client); json(LinkClients(accounts.clients(client.clientId)).toJson())
                }
                route.startsWith("clients/") && method == "DELETE" -> {
                    val id = route.removePrefix("clients/").let { if (it == "self") client.clientId else { owner(client); it } }
                    val empty = remove(id)
                    HttpResponse(204, onWriteFinished = { if (empty) lastRemoved() })
                }
                else -> throw LinkFault(404, "not_found")
            }
        }
    }

    fun remove(id: String): Boolean = synchronized(authority) {
        if (!accounts.remove(id)) throw LinkFault(404, "not_found")
        events.revoke(id)
        accounts.clients(null).isEmpty()
    }

    private fun owner(client: LinkClient) { if (client.role != "owner") throw LinkFault(403, "forbidden") }
    private fun version(request: HttpRequest): Int {
        if (request.headers["x-link-proto"] != VERSION.toString()) throw LinkFault(400, "proto_unsupported")
        return VERSION
    }
    private fun body(request: HttpRequest) = UpdateJson.read(request.body, LinkLimits.jsonBytes)

    companion object {
        const val VERSION = 1
        const val PREFIX = "/link/v$VERSION/"
        private fun component(value: String) = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        fun query(target: String): Map<String, String> = buildMap {
            for (pair in target.substringAfter('?', "").split('&').filter(String::isNotEmpty)) {
                val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
                require(put(key, URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")) == null)
            }
        }
        fun json(value: Any, status: Int = 200) = HttpResponse(status, listOf("Content-Type" to "application/json; charset=utf-8", "Cache-Control" to "no-store"), value.toString().toByteArray(Charsets.UTF_8))
        fun error(fault: LinkFault): HttpResponse {
            val version = VERSION.toLong().takeIf { fault.code == "proto_unsupported" }
            return json(LinkFailure(LinkErrorDetail(fault.code, fault.code.replace('_', ' '), fault.retryAfter, version, version, fault.received, fault.rev, fault.fields,
                fault.problems?.map { LinkFailureProblem(it.key, it.reason) }, fault.reason, fault.offer)).toJson(), fault.status)
        }
    }
}
