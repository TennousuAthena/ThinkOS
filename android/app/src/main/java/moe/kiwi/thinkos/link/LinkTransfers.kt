package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.net.runNetworkTask
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal class LinkTransfers(private val metadata: File, private val external: File?, private val library: LinkLibrary,
                            private val albums: LinkAlbums, private val reserve: () -> Long, private val background: () -> Boolean,
                            private val async: Executor, private val event: (LinkTransferEvent) -> Unit,
                            private val wall: () -> Long = System::currentTimeMillis, private val free: () -> Long = { metadata.usableSpace },
                            private val log: (String) -> Unit = {}) {
    private data class Entry(val id: String, val client: String, val request: LinkTransferRequest, val fallback: Boolean,
                             var since: Long, var target: String = "", var state: String = "receiving", var failure: String? = null,
                             var digest: MessageDigest? = null, var lastEvent: Long = Long.MIN_VALUE / 2)
    private val entries = linkedMapOf<String, Entry>()
    private val canMove = mutableMapOf<String, Boolean>()
    private val local = File(metadata, "staging")
    private val records = File(metadata, "transfers")
    private var loaded = false
    private val rangePattern = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
    private val day = 86400000L
    private fun stage(entry: Entry) = File(if (entry.fallback) local else requireNotNull(external), entry.id + ".part")
    private fun record(entry: Entry) = File(records, entry.id + ".json")
    private fun size(entry: Entry) = if (entry.state == "done") entry.request.size else stage(entry).length()
    private fun save(entry: Entry) {
        writeLinkJson(record(entry), JSONObject().put("id", entry.id).put("client", entry.client).put("request", entry.request.toJson())
            .put("fallback", entry.fallback).put("since", entry.since).put("target", entry.target).put("state", entry.state).put("failure", entry.failure))
    }
    private fun hidden(entry: Entry, target: File) = File(target.parentFile, ".thinkos-" + entry.id + ".part")
    private fun stamp(entry: Entry) = maxOf(entry.since, stage(entry).lastModified())

    @Synchronized fun cleanup() {
        load()
        val cutoff = wall() - day
        for (entry in entries.values.toList()) if (entry.state != "committing" && stamp(entry) < cutoff) remove(entry)
    }
    private fun load() {
        if (loaded) return
        Files.createDirectories(records.toPath()); Files.createDirectories(local.toPath())
        Files.newDirectoryStream(records.toPath(), "*.json").use { files ->
            for (path in files) {
                val data = readLinkJson(path.toFile()) ?: continue
                val id = data.getString("id"); require(UUID.fromString(id).toString() == id && path.fileName.toString() == id + ".json")
                val entry = Entry(id, data.getString("client"), LinkTransferRequest.fromJson(data.getJSONObject("request")), data.getBoolean("fallback"), data.getLong("since"), data.getString("target"), data.getString("state"), data.optString("failure").takeIf { it.isNotEmpty() })
                entries[id] = entry
                if (entry.state == "committing") recover(entry)
            }
        }
        loaded = true
    }
    private fun recover(entry: Entry) {
        val target = library.paths.resolve(entry.request.root, entry.target, write = true)
        Files.deleteIfExists(hidden(entry, target).toPath())
        val installed = Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS) && target.length() == entry.request.size &&
            FileChannel.open(target.toPath(), READ, NOFOLLOW_LINKS).use { streamDigest(Channels.newInputStream(it)).digest().linkHex() == entry.request.sha256 }
        if (installed) finish(entry) else { entry.state = "receiving"; entry.digest = null; save(entry) }
    }
    private fun direct(root: String): Boolean = canMove.getOrPut(root) {
        if (external == null) return@getOrPut false
        val dest = library.paths.root(root, true)
        try {
            Files.createDirectories(external.toPath())
            val marker = File(external, ".nomedia")
            if (!marker.exists()) marker.createNewFile()
            val from = Files.createTempFile(external.toPath(), ".check-", ".part")
            val to = dest.toPath().resolve(from.fileName)
            try { Files.move(from, to, ATOMIC_MOVE); fsyncDirectory(dest); fsyncDirectory(external); true }
            finally { Files.deleteIfExists(from); Files.deleteIfExists(to) }
        } catch (error: IOException) { false }
    }
    private fun priority(entry: LinkTransferRequest) {
        if (entry.priority == "background" && !background()) throw LinkFault(503, "busy", 5000)
    }
    private fun available(extra: Long = 0) {
        var needed = reserve() + extra
        for (entry in entries.values) if (entry.state == "receiving" || entry.state == "committing") {
            needed += (entry.request.size - size(entry)).coerceAtLeast(0L)
            if (entry.fallback) needed += entry.request.size - (if (entry.state == "committing" && entry.target.isNotEmpty()) hidden(entry, library.paths.resolve(entry.request.root, entry.target)).length() else 0L)
        }
        if (free() < needed) throw LinkFault(507, "no_space")
    }
    private fun checked(client: String, id: String): Entry {
        cleanup()
        val entry = entries[id]?.takeIf { it.client == client } ?: throw LinkFault(404, "not_found")
        if (entry.state == "receiving" && entry.digest == null) {
            entry.digest = FileChannel.open(stage(entry).toPath(), READ, NOFOLLOW_LINKS).use { streamDigest(Channels.newInputStream(it)) }
        }
        return entry
    }
    private fun publish(entry: Entry) {
        val now = System.nanoTime()/1000000
        if (entry.state != "receiving" || now - entry.lastEvent >= 500) {
            entry.lastEvent = now; event(LinkTransferEvent("transfer", entry.id, entry.state, size(entry), entry.request.size))
        }
    }
    @Synchronized fun create(client: String, request: LinkTransferRequest): Pair<Int, JSONObject> {
        cleanup(); priority(request)
        require(request.size > 0)
        if (request.size > LinkMediaType.maximum(request.root)) throw LinkFault(413, "too_large")
        val dir = albums.allowTransfer(request, client)
        val name = LinkMediaPaths.segment(request.name)
        if (!LinkMediaType.allowed(request.root, name)) throw LinkFault(415, "unsupported_type")
        val fullPath = LinkMediaPaths.join(dir, name)
        val target = library.paths.resolve(request.root, fullPath, write = true, parents = true)
        if (target.isDirectory) throw LinkFault(409, "not_applicable")
        val normalized = request.copy(dir = dir, name = name)
        entries.values.firstOrNull { it.client == client && it.request == normalized && it.state in setOf("receiving", "committing") }?.let {
            return 201 to LinkTransferCreated(it.id, LinkLimits.chunkBytes.toLong(), size(it)).toJson()
        }
        library.duplicate(request.root, dir, request.size, request.sha256)?.let { return 200 to LinkTransferDone(true, it).toJson() }
        if (target.exists() && request.onConflict == "skip") return 200 to LinkTransferDone(true, library.item(request.root, fullPath)).toJson()
        if (entries.values.count { it.state in setOf("receiving", "committing") } >= LinkLimits.activeTransfers) throw LinkFault(409, "too_many_transfers")
        val fallback = !direct(request.root)
        available(request.size * if (fallback) 2 else 1)
        val entry = Entry(UUID.randomUUID().toString(), client, normalized, fallback, wall(), digest = MessageDigest.getInstance("SHA-256"))
        Files.createFile(stage(entry).toPath())
        try { save(entry) } catch (error: Exception) { Files.deleteIfExists(stage(entry).toPath()); throw error }
        entries[entry.id] = entry; publish(entry)
        return 201 to LinkTransferCreated(entry.id, LinkLimits.chunkBytes.toLong(), 0L).toJson()
    }
    @Synchronized fun put(client: String, id: String, header: String?, body: ByteArray): JSONObject {
        val entry = checked(client, id); priority(entry.request)
        val match = rangePattern.matchEntire(header.orEmpty()) ?: throw LinkFault(400, "bad_request")
        val first = match.groupValues[1].toLongOrNull(); val last = match.groupValues[2].toLongOrNull(); val total = match.groupValues[3].toLongOrNull()
        val received = size(entry)
        if (entry.state != "receiving" || first != received || total != entry.request.size || body.isEmpty() || body.size > LinkLimits.chunkBytes || last != received + body.size - 1 || last >= total) throw LinkFault(409, "range_mismatch", received = received)
        available()
        try {
            FileChannel.open(stage(entry).toPath(), WRITE, NOFOLLOW_LINKS).use { out ->
                require(out.size() == received); out.position(received)
                val bytes = ByteBuffer.wrap(body)
                while (bytes.hasRemaining()) out.write(bytes)
            }
        } catch (error: Exception) { entry.digest = null; throw error }
        entry.digest!!.update(body); entry.since = wall(); publish(entry)
        return LinkTransferOffset(received + body.size).toJson()
    }
    @Synchronized fun status(client: String, id: String): JSONObject {
        val entry = checked(client, id)
        return LinkTransferStatus(size(entry), entry.request.size, entry.state).toJson().also { if (entry.failure != null) it.put("error", entry.failure) }
    }
    private fun destination(entry: Entry): String {
        val req = entry.request
        val preferred = LinkMediaPaths.join(req.dir, req.name)
        val first = library.paths.resolve(req.root, preferred, write = true)
        val taken = { path: String -> entries.values.any { it !== entry && it.state == "committing" && it.request.root == req.root && it.target == path } }
        if (!taken(preferred) && (!first.exists() || req.onConflict == "replace" || req.albumId != null)) return preferred
        for (count in 2..10000) {
            val name = first.nameWithoutExtension + " (" + count + ")." + first.extension
            val path = LinkMediaPaths.join(req.dir, name)
            if (!taken(path) && !library.paths.resolve(req.root, path, write = true).exists()) return path
        }
        throw LinkFault(409, "not_applicable")
    }
    @Synchronized fun commit(client: String, id: String): Pair<Int, JSONObject> {
        val entry = checked(client, id); val req = entry.request
        if (entry.state == "done") return 200 to LinkCommitted(library.item(req.root, entry.target)).toJson()
        if (entry.state == "committing") return 202 to JSONObject().put("state", "committing")
        if (entry.state != "receiving") throw LinkFault(409, "not_applicable")
        priority(req); albums.allowTransfer(req, client); available()
        if (size(entry) != req.size) throw LinkFault(409, "range_mismatch", received = size(entry))
        val hash = entry.digest!!.digest().linkHex(); entry.digest = null
        if (hash != req.sha256) { remove(entry); throw LinkFault(422, "hash_mismatch") }
        FileChannel.open(stage(entry).toPath(), READ, WRITE, NOFOLLOW_LINKS).use { source ->
            val head = ByteBuffer.allocate(minOf(4096L, req.size).toInt()); while (head.hasRemaining() && source.read(head) >= 0) { }
            if (!LinkMediaType.verify(req.name, head.array())) { remove(entry); throw LinkFault(415, "unsupported_type") }
            source.force(true)
        }
        entry.target = destination(entry); entry.state = "committing"; entry.since = wall(); save(entry)
        if (entry.fallback) {
            try {
                async.execute { runNetworkTask("async commit", log) { copyAndPublish(entry) } }
            } catch (_: RejectedExecutionException) {
                entry.state = "receiving"; save(entry)
                throw LinkFault(503, "busy", 500)
            }
            return 202 to JSONObject().put("state", "committing")
        }
        val destination = library.paths.resolve(req.root, entry.target, write = true)
        try {
            Files.move(stage(entry).toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            fsyncDirectory(destination.parentFile!!); fsyncDirectory(stage(entry).parentFile!!)
            return 200 to LinkCommitted(finish(entry)).toJson()
        } catch (error: IOException) { recover(entry); throw error }
    }
    private fun copyAndPublish(entry: Entry) {
        var created: File? = null
        try {
            val dest = library.paths.resolve(entry.request.root, entry.target, write = true)
            val temp = hidden(entry, dest)
            Files.createFile(temp.toPath())
            created = temp
            FileChannel.open(stage(entry).toPath(), READ, NOFOLLOW_LINKS).use { source -> FileChannel.open(temp.toPath(), WRITE, NOFOLLOW_LINKS).use { target ->
                val buf = ByteBuffer.allocate(128 * 1024)
                while (true) {
                    buf.clear(); if (source.read(buf) < 0) break
                    if (free() - buf.position() < reserve()) throw LinkFault(507, "no_space")
                    buf.flip(); while (buf.hasRemaining()) target.write(buf)
                }
                if (target.size() != entry.request.size) throw IOException("Incomplete stage")
                target.force(true)
            } }
            synchronized(this) {
                albums.allowTransfer(entry.request, entry.client)
                require(library.paths.resolve(entry.request.root, entry.target, write = true) == dest)
                Files.move(temp.toPath(), dest.toPath(), ATOMIC_MOVE, REPLACE_EXISTING); fsyncDirectory(dest.parentFile!!); finish(entry)
            }
        } catch (failure: Throwable) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            synchronized(this) {
                if (entry.state != "done") {
                    entry.state = "error"; entry.failure = (failure as? LinkFault)?.code ?: "unavailable"; save(entry); publish(entry)
                }
            }
            throw failure
        } finally { created?.let { Files.deleteIfExists(it.toPath()) } }
    }
    private fun finish(entry: Entry): LinkLibraryItem {
        val item = library.record(entry.request.root, entry.target, entry.request.sha256)
        entry.state = "done"; entry.since = wall(); save(entry); Files.deleteIfExists(stage(entry).toPath()); publish(entry)
        return item
    }
    @Synchronized fun cancel(client: String, id: String) {
        val entry = checked(client, id)
        if (entry.state == "committing") throw LinkFault(409, "not_applicable")
        entry.state = "cancelled"; publish(entry); remove(entry)
    }
    private fun remove(entry: Entry) {
        Files.deleteIfExists(stage(entry).toPath()); Files.deleteIfExists(record(entry).toPath()); entries.remove(entry.id)
    }
}
