package moe.kiwi.thinkos.link

import moe.kiwi.thinkos.net.HttpResponse
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.TreeSet

internal fun fsyncDirectory(dir: File) { FileChannel.open(dir.toPath(), READ).use { it.force(true) } }
internal fun readLinkJson(file: File, limit: Int = LinkLimits.jsonBytes): JSONObject? {
    if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return null
    return FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS).use { channel ->
        require(channel.size() in 1..limit.toLong())
        val data = ByteBuffer.allocate(channel.size().toInt())
        while (data.hasRemaining()) if (channel.read(data) < 0) throw IOException("Incomplete JSON")
        moe.kiwi.thinkos.update.UpdateJson.read(data.array(), limit)
    }
}
internal fun writeLinkJson(file: File, data: JSONObject) {
    val dir = file.parentFile!!
    Files.createDirectories(dir.toPath())
    val temp = Files.createTempFile(dir.toPath(), ".thinkos-", ".json").toFile()
    try {
        temp.outputStream().use { out -> out.write(data.toString().toByteArray(Charsets.UTF_8)); out.fd.sync() }
        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        fsyncDirectory(dir)
    } finally { Files.deleteIfExists(temp.toPath()) }
}
internal fun streamDigest(input: InputStream, digest: MessageDigest = MessageDigest.getInstance("SHA-256")): MessageDigest {
    val buffer = ByteArray(65536)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return digest
        digest.update(buffer, 0, count)
    }
}

internal class LinkLibrary(val paths: LinkMediaPaths, private val privateDir: File, private val changed: (String) -> Unit) {
    private fun index(root: String, path: String): File {
        val key = MessageDigest.getInstance("SHA-256").digest((root + "/" + path).toByteArray(Charsets.UTF_8)).linkHex()
        return File(privateDir, "index/" + key.take(2) + "/" + key)
    }

    fun item(root: String, path: String, file: File = paths.resolve(root, path)): LinkLibraryItem {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || !LinkMediaType.allowed(root, file.name)) throw LinkFault(404, "not_found")
        val size = file.length()
        val modified = file.lastModified()
        val saved = readLinkJson(index(root, path))?.takeIf { it.optLong("size", -1) == size && it.optLong("mtime", -1) == modified }
        return LinkLibraryItem(path, file.name, LinkMediaType.kind(root), size, modified, saved?.getString("sha256"))
    }

    fun record(root: String, path: String, digest: String): LinkLibraryItem {
        val dest = paths.resolve(root, path, write = true)
        writeLinkJson(index(root, path), JSONObject().put("size", dest.length()).put("mtime", dest.lastModified()).put("sha256", digest))
        changed(root)
        return item(root, path, dest)
    }

    fun delete(root: String, path: String) {
        val file = paths.existing(root, path, write = true)
        if (!LinkMediaType.allowed(root, file.name) || !Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile)
            throw LinkFault(404, "not_found")
        Files.delete(file.toPath())
        try {
            fsyncDirectory(file.parentFile!!)
            Files.deleteIfExists(index(root, path).toPath())
        } finally { changed(root) }
    }

    fun duplicate(root: String, dir: String, size: Long, hash: String): LinkLibraryItem? {
        val folder = paths.resolve(root, dir)
        if (!folder.isDirectory) return null
        Files.newDirectoryStream(folder.toPath()).use { stream ->
            for (entry in stream) {
                val file = entry.toFile()
                if (!Files.isRegularFile(entry, NOFOLLOW_LINKS) || file.length() != size || !LinkMediaType.allowed(root, file.name)) continue
                val name = runCatching { LinkMediaPaths.existingSegment(file.name) }.getOrNull() ?: continue
                val relative = if (dir.isEmpty()) name else "$dir/$name"
                val candidate = item(root, relative, file)
                val digest = candidate.sha256 ?: FileChannel.open(entry, READ, NOFOLLOW_LINKS).use { streamDigest(Channels.newInputStream(it)).digest().linkHex() }
                if (digest == hash) return candidate
            }
        }
        return null
    }

    fun list(root: String, dir: String, cursor: String?, limit: Int): LinkLibraryPage {
        require(limit in 1..LinkLimits.libraryPage)
        val folder = paths.existing(root, dir)
        if (!folder.isDirectory) { if (dir.isEmpty()) return LinkLibraryPage(emptyList(), emptyList(), null); throw LinkFault(404, "not_found") }
        val entries = TreeSet<String>()
        Files.newDirectoryStream(folder.toPath()).use { stream ->
            for (entry in stream) {
                val name = runCatching { LinkMediaPaths.existingSegment(entry.fileName.toString()) }.getOrNull() ?: continue
                if (cursor != null && name <= cursor) continue
                if (!Files.isDirectory(entry, NOFOLLOW_LINKS) && !(Files.isRegularFile(entry, NOFOLLOW_LINKS) && LinkMediaType.allowed(root, name))) continue
                entries.add(name)
                if (entries.size > limit + 1) entries.pollLast()
            }
        }
        val more = entries.size > limit
        if (more) entries.pollLast()
        val dirs = mutableListOf<String>(); val items = mutableListOf<LinkLibraryItem>()
        for (name in entries) {
            val path = if (dir.isEmpty()) name else "$dir/$name"
            val file = File(folder, name)
            if (Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) dirs.add(name) else items.add(item(root, path, file))
        }
        return LinkLibraryPage(dirs, items, if (more) entries.last() else null)
    }

    fun usage(root: String): LinkRootUsage {
        val base = paths.root(root)
        if (!base.isDirectory) return LinkRootUsage(0, 0)
        var bytes = 0L; var files = 0L
        fun visit(folder: File, depth: Int) {
            Files.newDirectoryStream(folder.toPath()).use { stream ->
                for (entry in stream) {
                    val name = entry.fileName.toString()
                    if (name.startsWith('.')) continue
                    if (Files.isDirectory(entry, NOFOLLOW_LINKS) && depth < 8) visit(entry.toFile(), depth + 1)
                    if (Files.isRegularFile(entry, NOFOLLOW_LINKS) && LinkMediaType.allowed(root, name)) { bytes += Files.size(entry); files++ }
                }
            }
        }
        visit(base, 1)
        return LinkRootUsage(bytes, files)
    }

    fun queueItem(root: String, path: String): moe.kiwi.thinkos.media.MediaEntry {
        require(root == "music" || root == "movies")
        val file = paths.existing(root, path)
        val media = item(root, path, file)
        return moe.kiwi.thinkos.media.MediaEntry(file.toURI().toASCIIString(), media.name, kind = media.kind)
    }

    fun download(root: String, path: String, range: String?): HttpResponse {
        val file = paths.existing(root, path)
        item(root, path, file)
        val channel = FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS)
        try {
            val size = channel.size()
            val bounds = byteRange(size, range) ?: run {
                channel.close()
                val failure = LinkApi.error(LinkFault(416, "range_mismatch"))
                return HttpResponse(failure.status, failure.headers + ("Content-Range" to "bytes */$size"), failure.body)
            }
            val first = bounds.first; val last = bounds.last
            val count = last - first + 1
            val headers = mutableListOf("Accept-Ranges" to "bytes", "Content-Type" to "application/octet-stream", "Cache-Control" to "no-store", "Content-Length" to count.toString())
            if (range != null) headers.add("Content-Range" to "bytes " + first + "-" + last + "/" + size)
            channel.position(first)
            return HttpResponse(if (range == null) 200 else 206, headers, onWriteFinished = { channel.close() }, stream = { output ->
                val buffer = ByteBuffer.allocate(65536)
                var remaining = count
                while (remaining > 0) {
                    buffer.clear(); buffer.limit(minOf(remaining, buffer.capacity().toLong()).toInt())
                    val read = channel.read(buffer)
                    if (read < 0) throw IOException("Media changed during download")
                    output.write(buffer.array(), 0, read); remaining -= read
                }
            })
        } catch (error: Exception) { channel.close(); throw error }
    }

    companion object {
        fun byteRange(size: Long, header: String?): LongRange? {
            if (header == null) return 0L until size
            if (size == 0L) return null
            val match = Regex("bytes=([0-9]*)-([0-9]*)").matchEntire(header) ?: return null
            val (start, end) = match.destructured
            if (start.isEmpty()) {
                val suffix = end.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return (size - minOf(size, suffix)) until size
            }
            val first = start.toLongOrNull()?.takeIf { it < size } ?: return null
            val last = if (end.isEmpty()) size - 1 else end.toLongOrNull()?.takeIf { it >= first } ?: return null
            return first..minOf(last, size - 1)
        }
    }
}
