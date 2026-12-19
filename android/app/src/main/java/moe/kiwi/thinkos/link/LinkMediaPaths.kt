package moe.kiwi.thinkos.link

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.text.Normalizer
import java.util.Locale

internal class LinkMediaPaths(private val rootDirectory: (String) -> File, private val writable: (String) -> Boolean) {
    companion object {
        val roots = listOf("pictures", "music", "movies")

        fun segment(value: String): String {
            val name = existingSegment(Normalizer.normalize(value, Normalizer.Form.NFC))
            require(!name.startsWith('.'))
            if (name.any { it in "\\:*?\"<>|" }) throw LinkFault(400, "invalid_args")
            return name
        }

        fun existingSegment(name: String): String {
            require(name.isNotEmpty() && name != "." && name != ".." && name.toByteArray(Charsets.UTF_8).size <= 255)
            require(Charsets.UTF_8.newEncoder().canEncode(name) && name.none { it.isISOControl() || it == '/' })
            return name
        }

        fun relative(value: String, allowRoot: Boolean = false): String {
            if (value.isEmpty() && allowRoot) return ""
            val parts = value.split('/')
            require(parts.size <= 8)
            return parts.joinToString("/", transform = ::segment)
        }

        fun join(dir: String, name: String) = relative(if (dir.isEmpty()) segment(name) else relative(dir) + "/" + segment(name))
    }

    fun root(id: String, write: Boolean = false): File {
        require(id in roots)
        if (write && !writable(id)) throw LinkFault(503, "unavailable")
        val configured = rootDirectory(id)
        val base = File(configured.parentFile!!.canonicalFile, configured.name)
        require(!Files.isSymbolicLink(base.toPath()))
        if (write && !base.isDirectory && !base.mkdirs() && !base.isDirectory) throw LinkFault(503, "unavailable")
        return base
    }

    fun resolve(id: String, path: String, write: Boolean = false, parents: Boolean = false): File {
        val base = root(id, write)
        val normalized = relative(path, allowRoot = true)
        if (normalized.isEmpty()) return base
        var current = base
        val pieces = normalized.split('/')
        for ((index, name) in pieces.withIndex()) {
            val matches = if (current.isDirectory) Files.newDirectoryStream(current.toPath()).use { stream ->
                stream.asSequence().map { it.fileName.toString() }.filter { it.equals(name, ignoreCase = true) }.take(2).toList()
            } else emptyList()
            val child = File(current, name)
            if (matches.any { it != name } || (matches.isEmpty() && Files.exists(child.toPath(), NOFOLLOW_LINKS))) throw LinkFault(409, "not_applicable")
            require(!Files.isSymbolicLink(child.toPath()))
            require(child.canonicalFile.toPath().startsWith(base.toPath()))
            if (index < pieces.lastIndex) {
                if (write && parents && !Files.exists(child.toPath(), NOFOLLOW_LINKS)) Files.createDirectory(child.toPath())
                if (!Files.isDirectory(child.toPath(), NOFOLLOW_LINKS)) throw LinkFault(404, "not_found")
            }
            current = child
        }
        return current
    }

    fun existing(id: String, path: String, write: Boolean = false): File {
        val base = root(id, write)
        if (path.isEmpty()) return base
        val parts = path.split('/')
        require(parts.size <= 8)
        var current = base
        for (part in parts) {
            val name = existingSegment(part)
            if (!Files.isDirectory(current.toPath(), NOFOLLOW_LINKS) || !Files.newDirectoryStream(current.toPath()).use { entries ->
                    entries.any { it.fileName.toString() == name }
                }) throw LinkFault(404, "not_found")
            current = File(current, name)
            require(!Files.isSymbolicLink(current.toPath()) && current.canonicalFile.toPath().startsWith(base.toPath()))
        }
        return current
    }
}

internal object LinkMediaType {
    private val kinds = mapOf("pictures" to "image", "music" to "audio", "movies" to "video")
    private val extensions = mapOf("pictures" to setOf("jpg", "jpeg", "png", "gif", "webp", "bmp"),
        "music" to setOf("mp3", "m4a", "flac", "aac", "wav", "ogg", "oga", "opus", "ac3", "eac3", "mka"),
        "movies" to setOf("mp4", "m4v", "mov", "3gp", "webm", "mkv", "ts", "mpg", "mpeg", "vob", "avi", "flv"))
    fun kind(root: String) = kinds.getValue(root)
    fun allowed(root: String, name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT) in extensions[root].orEmpty()
    fun maximum(root: String): Long = when (root) { "pictures" -> 30L shl 20; "music" -> 500L shl 20; "movies" -> 4L shl 30; else -> throw IllegalArgumentException() }

    fun verify(name: String, bytes: ByteArray): Boolean {
        fun magic(vararg values: Int) = bytes.size >= values.size && values.indices.all { (bytes[it].toInt() and 255) == values[it] }
        fun word(value: String, at: Int = 0) = bytes.size >= at + value.length && String(bytes, at, value.length, Charsets.ISO_8859_1) == value
        fun uint(at: Int) = bytes.getOrNull(at)?.toInt()?.and(255) ?: -1
        val iso = word("ftyp", 4) && bytes.size >= 12
        val ebml = magic(0x1a, 0x45, 0xdf, 0xa3)
        val containsWebm = bytes.toString(Charsets.ISO_8859_1).contains("webm")
        return when (name.substringAfterLast('.').lowercase(Locale.ROOT)) {
            "jpg", "jpeg" -> magic(255, 216, 255)
            "png" -> magic(137, 80, 78, 71, 13, 10, 26, 10)
            "gif" -> word("GIF87a") || word("GIF89a")
            "bmp" -> word("BM") && bytes.size >= 14
            "webp" -> word("RIFF") && word("WEBP", 8)
            "wav" -> word("RIFF") && word("WAVE", 8)
            "avi" -> word("RIFF") && word("AVI ", 8)
            "flac" -> word("fLaC")
            "mp3" -> word("ID3") || (uint(0) == 255 && uint(1) in 0..255 && uint(1) and 0xe0 == 0xe0 && uint(1) and 6 != 0)
            "aac" -> uint(0) == 255 && uint(1) in 0..255 && uint(1) and 0xf6 == 0xf0
            "ogg", "oga", "opus" -> word("OggS") && (bytes.toString(Charsets.ISO_8859_1).contains("OpusHead") || bytes.toString(Charsets.ISO_8859_1).contains("vorbis"))
            "ac3", "eac3" -> magic(0x0b, 0x77) && bytes.size > 5 && ((uint(5) ushr 3) > 10) == name.endsWith(".eac3", true)
            "webm" -> ebml && containsWebm
            "mkv", "mka" -> ebml && bytes.toString(Charsets.ISO_8859_1).contains("matroska")
            "mp4", "m4a", "m4v", "mov", "3gp" -> iso && !listOf("avif", "avis", "heic", "heix", "mif1").any { word(it, 8) }
            "ts" -> uint(0) == 0x47 && uint(188) == 0x47
            "mpeg", "mpg", "vob" -> magic(0, 0, 1, 0xba) && uint(4) in 0x40..0x7f
            "flv" -> word("FLV") && uint(3) == 1
            else -> false
        }
    }
}
