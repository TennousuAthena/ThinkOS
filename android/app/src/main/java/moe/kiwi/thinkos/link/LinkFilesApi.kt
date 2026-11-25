package moe.kiwi.thinkos.link

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Environment
import android.os.Process
import moe.kiwi.thinkos.net.HttpRequest
import moe.kiwi.thinkos.net.HttpResponse
import moe.kiwi.thinkos.net.runNetworkTask
import moe.kiwi.thinkos.update.UpdateJson
import java.io.File
import java.net.URLDecoder
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal class LinkFilesApi(app: Context, private val reserve: () -> Long, private val device: LinkDeviceRuntime,
                           private val pluginChange: (String) -> Unit, private val event: (JSONObject) -> Unit) {
    private val io = ScheduledThreadPoolExecutor(2) { task -> Thread({
        runNetworkTask("media priority", ::linkLog) { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
        runNetworkTask("media worker", ::linkLog) { task.run() }
    }, "ThinkOS-Link-Media") }
    private val directory = File(app.noBackupFilesDir, "link")
    private val externalDirectory = app.getExternalFilesDir(null)
    private val paths = LinkMediaPaths({ id -> when (id) {
        "pictures" -> app.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: throw LinkFault(503, "unavailable")
        "music" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        "movies" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        else -> throw LinkFault(404, "not_found")
    } }, { it == "pictures" || app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED })
    private val pendingTransfers = mutableMapOf<String, LinkTransferEvent>()
    private val library: LinkLibrary = LinkLibrary(paths, directory) { updates.changed(it) }
    private val updates = LinkLibraryUpdates({ delay, task -> io.schedule({ runNetworkTask("library update", ::linkLog, task) }, delay, TimeUnit.MILLISECONDS) },
        io, library::usage, pluginChange) { event(it.toJson()) }
    private val albums = LinkAlbums(library) { id, rev -> event(LinkAlbumEvent("album", id, rev).toJson()) }
    private val transfers by lazy { LinkTransfers(directory, externalDirectory?.let { File(it, ".link-staging") }, library, albums, reserve, device::backgroundAllowed, io, ::transferChanged, free = ::freeBytes, log = ::linkLog) }
    private val mutation get() = transfers
    init { io.scheduleWithFixedDelay({ runNetworkTask("transfer cleanup", ::linkLog) { transfers.cleanup() } }, 1, 30, TimeUnit.MINUTES) }

    private fun transferChanged(update: LinkTransferEvent) {
        synchronized(pendingTransfers) {
            if (pendingTransfers.put(update.id, update) != null) return
            io.schedule({
                val latest = synchronized(pendingTransfers) { pendingTransfers.remove(update.id) }
                latest?.let { runNetworkTask("transfer event", ::linkLog) { event(it.toJson()) } }
            }, 500, TimeUnit.MILLISECONDS)
        }
    }
    private fun freeBytes(): Long = minOf(directory.usableSpace, externalDirectory?.usableSpace ?: Long.MAX_VALUE)
    fun space() = LinkStorageSpace(freeBytes(), reserve())
    private fun storage(): JSONObject {
        val current = space(); return LinkStorage(current.freeBytes, current.reserveBytes, updates.snapshot()).toJson()
    }
    fun handle(request: HttpRequest, route: String, client: LinkClient): HttpResponse = try {
        io.submit<HttpResponse> { dispatch(request, route, client) }.get()
    } catch (failure: ExecutionException) {
        when (val error = failure.cause) {
            is java.nio.file.NoSuchFileException -> throw LinkFault(404, "not_found")
            is java.io.IOException, is SecurityException -> throw LinkFault(503, "unavailable")
            else -> throw error ?: failure
        }
    }
    private fun dispatch(req: HttpRequest, route: String, client: LinkClient): HttpResponse {
        val id = client.clientId; val method = req.method
        val query = mutableMapOf<String,String>()
        for (pair in req.target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }) {
            val key = decode(pair.substringBefore('=')); require(key !in query); query[key] = decode(pair.substringAfter('=', ""))
        }
        fun json() = UpdateJson.read(req.body, LinkLimits.jsonBytes)
        fun integer(key: String, default: Int, maximum: Int) = query[key]?.let { it.toIntOrNull()?.takeIf { n -> n in 1..maximum } ?: throw IllegalArgumentException() } ?: default
        val part = route.split('/').map(::decode)
        require(part.none { '/' in it || it.isEmpty() })
        val key = part.getOrNull(1).orEmpty()
        return when {
            route == "storage" && method == "GET" -> LinkApi.json(storage())
            route == "transfers" && method == "POST" -> synchronized(mutation) { transfers.create(id, LinkTransferRequest.fromJson(json())).let { (status, data) -> LinkApi.json(data, status) } }
            part.first() == "transfers" && part.size == 2 -> when (method) {
                "PUT" -> LinkApi.json(transfers.put(id, key, req.headers["content-range"], req.body))
                "GET" -> LinkApi.json(transfers.status(id, key))
                "DELETE" -> { transfers.cancel(id, key); HttpResponse(204) }
                else -> throw LinkFault(404, "not_found")
            }
            part.first() == "transfers" && part.size == 3 && part.last() == "commit" && method == "POST" -> synchronized(mutation) { transfers.commit(id, key).let { (status, data) -> LinkApi.json(data, status) } }
            part.first() == "library" && part.size == 2 && method == "GET" -> LinkApi.json(library.list(key, LinkMediaPaths.relative(query["dir"].orEmpty(), true), query["cursor"], integer("limit", 100, 200)).toJson())
            part.first() == "library" && part.size == 3 && part.last() == "file" -> {
                val path = LinkMediaPaths.relative(query.getValue("path"))
                when (method) {
                    "GET" -> library.download(key, path, req.headers["range"])
                    "DELETE" -> synchronized(mutation) { albums.allowDelete(key, path); library.delete(key, path); HttpResponse(204) }
                    else -> throw LinkFault(404, "not_found")
                }
            }
            route == "albums" && method == "GET" -> LinkApi.json(albums.list())
            part.first() == "albums" && part.size == 2 && method == "PUT" -> synchronized(mutation) { LinkApi.json(albums.update(key, id, json()).toJson()) }
            part.first() == "albums" && part.size == 2 && method == "DELETE" -> synchronized(mutation) { albums.delete(key); HttpResponse(204) }
            route == "logs" && method == "GET" -> LinkApi.json(LinkHistory.read(query["since"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw IllegalArgumentException() } ?: 0L, integer("limit", 100, 500)))
            route == "screenshot" && method == "GET" -> HttpResponse(200, listOf("Content-Type" to "image/png", "Cache-Control" to "no-store"), device.screenshot())
            else -> throw LinkFault(404, "not_found")
        }
    }
    fun queue(args: JSONObject) {
        val result = io.submit<List<moe.kiwi.thinkos.media.MediaEntry>> {
            val items = args.getJSONArray("items"); require(items.length() in 1..200)
            List(items.length()) { index ->
                val entry = items.getJSONObject(index); val root = entry.getString("root"); require(root == "music" || root == "movies")
                val path = LinkMediaPaths.relative(entry.getString("path")); val file = paths.resolve(root, path); val item = library.item(root, path, file)
                moe.kiwi.thinkos.media.MediaEntry(file.toURI().toASCIIString(), item.name, kind = item.kind)
            }
        }
        val items = try { result.get() } catch (e: ExecutionException) { throw e.cause ?: e }
        device.queue(items, wireInt(args.get("start"), 1, items.size.toLong()).toInt())
    }
    companion object {
        val groups = setOf("transfers", "library", "albums", "storage", "screenshot", "logs")
        private fun decode(value: String): String = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    }
}

internal object LinkHistory {
    private val items = java.util.ArrayDeque<JSONObject>()
    @Synchronized fun add(event: String) {
        if (items.size >= 500) items.removeFirst()
        items.addLast(JSONObject().put("at", System.currentTimeMillis()).put("event", event))
    }
    @Synchronized fun read(since: Long, limit: Int) = org.json.JSONArray(items.filter { it.getLong("at") >= since }.takeLast(limit))
}
