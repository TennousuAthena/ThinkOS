package moe.kiwi.thinkos.link

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal class LinkAlbums(private val library: LinkLibrary, private val changed: (String, Long) -> Unit) {
    private val root = "pictures"
    private val manifest = ".thinkos-album.json"
    private data class Album(val id: String, val owner: String, val update: LinkAlbumUpdate) {
        fun info() = LinkAlbumInfo(id, update.name, owner, update.rev, update.items.size.toLong(), update.items.sumOf { it.size })
    }
    private fun file(id: String, write: Boolean = false) = File(library.paths.resolve(root, LinkMediaPaths.segment(id), write), manifest)
    private fun album(id: String): Album? {
        val directory = try { library.paths.existing(root, LinkMediaPaths.existingSegment(id)) }
            catch (fault: LinkFault) { if (fault.status == 404) return null else throw fault }
        val data = readLinkJson(File(directory, manifest)) ?: return null
        require(data.getString("albumId") == id)
        return Album(id, data.getString("ownerClientId"), LinkAlbumUpdate.fromJson(data))
    }
    fun list(): JSONArray {
        val all = JSONArray(); val base = library.paths.root(root)
        if (base.isDirectory) Files.newDirectoryStream(base.toPath()).use { entries ->
            for (entry in entries) {
                if (!Files.isDirectory(entry, NOFOLLOW_LINKS) || !Files.isRegularFile(entry.resolve(manifest), NOFOLLOW_LINKS)) continue
                val id = LinkMediaPaths.segment(entry.fileName.toString())
                album(id)?.let { all.put(it.info().toJson()) }
            }
        }
        return all
    }

    fun allowTransfer(request: LinkTransferRequest, client: String): String {
        val dir = LinkMediaPaths.relative(request.dir, true)
        val id = request.albumId
        if (id == null) {
            if (request.root == root && dir.isNotEmpty() && album(dir.substringBefore('/')) != null) throw LinkFault(409, "not_applicable")
            return dir
        }
        require(request.root == root && (dir.isEmpty() || dir == id))
        val album = album(id) ?: throw LinkFault(404, "not_found")
        if (album.owner != client) throw LinkFault(409, "album_owned_by_other")
        require(album.update.items.any { it.sha256 == request.sha256 && it.size == request.size && it.name == request.name })
        return LinkMediaPaths.segment(id)
    }

    fun allowDelete(rootId: String, path: String) {
        if (rootId == root && '/' in path && album(path.substringBefore('/')) != null) throw LinkFault(409, "not_applicable")
    }

    fun update(id: String, client: String, body: JSONObject): LinkAlbumMissing {
        if (body.getJSONArray("items").length() > LinkLimits.albumItems) throw LinkFault(413, "too_many_items")
        val parsed = LinkAlbumUpdate.fromJson(body)
        val next = parsed.copy(name = LinkMediaPaths.segment(parsed.name))
        next.items.forEach { LinkMediaPaths.segment(it.name) }
        require(next.items.map { it.name }.distinct().size == next.items.size)
        require(next.items.all { it.name == it.sha256.take(16) + ".jpg" && it.size in 1..LinkMediaType.maximum(root) })
        val dest = file(id, true); val dir = dest.parentFile!!
        val previous = album(id)
        if (previous != null && previous.owner != client) throw LinkFault(409, "album_owned_by_other")
        val equal = previous?.update?.let { it.name == next.name && it.items == next.items } == true
        if (!equal && next.rev != (previous?.update?.rev ?: 0L)) throw LinkFault(409, "not_applicable")
        if (previous == null && dir.exists()) throw LinkFault(409, "not_applicable")
        if (!dir.exists()) Files.createDirectory(dir.toPath())
        val rev = if (equal) previous!!.update.rev else Math.addExact(previous?.update?.rev ?: 0L, 1L)
        val nextNames = next.items.mapTo(mutableSetOf()) { it.name }
        for (removed in previous?.update?.items.orEmpty().filter { it.name !in nextNames }) {
            val path = LinkMediaPaths.join(id, removed.name)
            if (Files.exists(library.paths.resolve(root, path).toPath(), NOFOLLOW_LINKS)) library.delete(root, path)
        }
        if (!equal) {
            writeLinkJson(dest, next.copy(rev = rev).toJson().put("albumId", id).put("ownerClientId", client))
            changed(id, rev)
        }
        val missing = next.items.filter { photo ->
            val path = LinkMediaPaths.join(id, photo.name)
            val media = library.paths.resolve(root, path)
            !Files.isRegularFile(media.toPath(), NOFOLLOW_LINKS) || library.item(root, path, media).sha256 != photo.sha256
        }.map { it.sha256 }
        return LinkAlbumMissing(missing, rev)
    }

    fun delete(id: String) {
        val dest = file(id, true)
        val album = album(id) ?: throw LinkFault(404, "not_found")
        for (photo in album.update.items) {
            val path = LinkMediaPaths.join(id, photo.name)
            if (Files.exists(library.paths.resolve(root, path).toPath(), NOFOLLOW_LINKS)) library.delete(root, path)
        }
        Files.delete(dest.toPath()); fsyncDirectory(dest.parentFile!!)
        val dir = dest.parentFile!!
        if (Files.newDirectoryStream(dir.toPath()).use { !it.iterator().hasNext() }) { Files.delete(dir.toPath()); fsyncDirectory(dir.parentFile!!) }
        changed(id, album.update.rev + 1)
    }
}
