package moe.kiwi.thinkos.localsend

import moe.kiwi.thinkos.link.LinkFault
import moe.kiwi.thinkos.link.LinkLibrary
import moe.kiwi.thinkos.link.LinkMediaPaths
import moe.kiwi.thinkos.link.LinkMediaType
import moe.kiwi.thinkos.link.fsyncDirectory
import moe.kiwi.thinkos.link.linkHex
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID

/**
 * Takes one file from the wire to where it belongs: photos, music and video into their media library (checked against the
 * file's own signature, and registered there), everything else, such as documents, archives and HEIC photos the gallery cannot
 * show, as it is into the shared Download folder, where the Files app finds it. Either way the file is written to a hidden part
 * file beside its destination (so the last step is a rename inside one directory), hashed on the way, compared with the hash
 * the sender gave, synced, and only then named. A file never appears half written, and an existing file is never replaced.
 */
internal class LocalSendLanding(
    private val paths: LinkMediaPaths,
    private val library: LinkLibrary,
    private val free: () -> Long,
    private val reserve: () -> Long,
    /** The shared Download folder, or null when this device has none. */
    private val downloads: () -> File?,
    /** Lets the rest of the system (the Files app) know about a file that arrived in [downloads]. */
    private val scan: (File) -> Unit = {},
) {
    private val naming = Any()

    /** Whether [bytes] more fit without eating into the reserve. */
    fun fits(bytes: Long): Boolean = free() - reserve() >= bytes

    /**
     * Where an offer goes: its media library when it is a photo, song or video the library can use and is no larger than that
     * library allows, [DOWNLOADS] for anything else up to [DOWNLOAD_MAX]. Null only for an empty file or one that is too big.
     */
    fun root(offer: LocalSendOffer): String? {
        LocalSendNames.root(LocalSendNames.clean(offer.name))?.let { media -> if (offer.size in 1..LinkMediaType.maximum(media)) return media }
        return DOWNLOADS.takeIf { offer.size in 1..DOWNLOAD_MAX }
    }

    /** Whether [root] can be written to right now (the storage permission, the folder). */
    fun writable(root: String): Boolean = try {
        if (root == DOWNLOADS) downloadFolder().let { it.isDirectory && it.canWrite() } else { paths.root(root, write = true); true }
    } catch (_: Exception) { false }

    private fun downloadFolder(): File {
        val folder = downloads() ?: throw LocalSendFault(500)
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw LocalSendFault(500)
        return folder
    }

    private fun base(root: String): File =
        if (root == DOWNLOADS) downloadFolder() else try { paths.root(root, write = true) } catch (_: LinkFault) { throw LocalSendFault(500) }

    /**
     * Reads exactly [slot]'s declared size from [input] and returns the name the file now has. [alive] is asked between reads
     * (a cancelled session stops the write); [progress] gets the byte count so far.
     */
    fun land(slot: LocalSendSessions.Slot, input: InputStream, alive: () -> Boolean, progress: (Long) -> Unit): String {
        val offer = slot.offer
        val name = LocalSendNames.clean(offer.name)
        val base = base(slot.root)
        val part = File(base, ".thinkos-ls-" + UUID.randomUUID() + ".part")
        Files.createFile(part.toPath())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val head = ByteArray(minOf(4096L, offer.size).toInt())
            var headFilled = 0
            var received = 0L
            var spaceChecked = 0L
            FileChannel.open(part.toPath(), WRITE, NOFOLLOW_LINKS).use { out ->
                val buffer = ByteArray(65536)
                while (received < offer.size) {
                    if (!alive()) throw LocalSendFault(409)
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), offer.size - received).toInt())
                    if (count < 0) throw IOException("short body")
                    digest.update(buffer, 0, count)
                    if (headFilled < head.size) {
                        val keep = minOf(count, head.size - headFilled)
                        System.arraycopy(buffer, 0, head, headFilled, keep); headFilled += keep
                    }
                    val bytes = ByteBuffer.wrap(buffer, 0, count)
                    while (bytes.hasRemaining()) out.write(bytes)
                    received += count
                    progress(received)
                    // The reserve is checked again while writing: a long transfer must not fill what the device needs to run.
                    if (received - spaceChecked >= SPACE_CHECK_BYTES) { spaceChecked = received; if (free() < reserve()) throw LocalSendFault(500) }
                }
                out.force(true)
            }
            // A photo, song or video must be what its name says (the library and the player trust the name); a plain file is not judged.
            if (slot.root != DOWNLOADS && !LinkMediaType.verify(name, head.copyOf(headFilled))) throw LocalSendFault(422)
            val hash = digest.digest().linkHex()
            if (offer.sha256 != null && offer.sha256 != hash) throw LocalSendFault(422)
            val chosen = synchronized(naming) {
                val unique = LocalSendNames.unique(name) { taken(slot.root, base, it) }
                val target = if (slot.root == DOWNLOADS) File(base, unique) else paths.resolve(slot.root, unique, write = true)
                Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE)
                fsyncDirectory(base)
                unique
            }
            if (slot.root == DOWNLOADS) scan(File(base, chosen)) else library.record(slot.root, chosen, hash)
            return chosen
        } finally {
            Files.deleteIfExists(part.toPath())
        }
    }

    /** Part files a crash left behind. Only called while nothing is being received. */
    fun cleanup(olderThanMillis: Long, now: Long = System.currentTimeMillis()) {
        val folders = LinkMediaPaths.roots.mapNotNull { root -> try { paths.root(root) } catch (_: Exception) { null } } +
            listOfNotNull(runCatching { downloads() }.getOrNull())
        for (directory in folders) {
            val leftovers = directory.listFiles { file -> file.name.startsWith(".thinkos-ls-") && file.name.endsWith(".part") } ?: continue
            for (file in leftovers) if (now - file.lastModified() > olderThanMillis) runCatching { Files.deleteIfExists(file.toPath()) }
        }
    }

    private fun taken(root: String, base: File, candidate: String): Boolean =
        if (root == DOWNLOADS) Files.exists(File(base, candidate).toPath(), NOFOLLOW_LINKS)
        else try {
            Files.exists(paths.resolve(root, candidate, write = true).toPath(), NOFOLLOW_LINKS)
        } catch (_: LinkFault) {
            true // a name that differs from an existing one only by case is taken on this library
        }

    companion object {
        /** The place for every file that is not a photo, song or video the libraries can use. */
        const val DOWNLOADS = "downloads"
        /** The largest plain file taken (decimal gigabytes, so the number on the screen and in the message agree). */
        const val DOWNLOAD_MAX = 4_000_000_000L
        private const val SPACE_CHECK_BYTES = 8L shl 20
    }
}
