package moe.kiwi.thinkos.link

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinkFilesTest {
    @get:Rule val sandbox = TemporaryFolder()
    private val privateDir get() = File(sandbox.root, "private")
    private var grant = true
    private var ambient = true
    private var free = 9000000000L
    private var now = System.currentTimeMillis()
    private val paths = LinkMediaPaths({ File(sandbox.root, it) }, { it == "pictures" || grant })
    private val library by lazy { LinkLibrary(paths, privateDir) {} }
    private val albums by lazy { LinkAlbums(library) { _, _ -> } }
    private fun service(external: File? = File(sandbox.root, "external"), executor: Executor = Executor { it.run() }) = LinkTransfers(privateDir, external, library, albums, { 1024L shl 20 }, { ambient }, executor, {}, { now }, { free })
    private val audio = "fLaCfirst song".toByteArray()
    private val photo = byteArrayOf(-1, -40, -1, 0, 1)
    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).linkHex()
    private fun song(name: String = "track.flac") = LinkTransferRequest("music", "", name, audio.size.toLong(), hash(audio))
    private fun expect(code: String, action: () -> Any?) = assertEquals(code, assertThrows(LinkFault::class.java) { action() }.code)
    private fun put(service: LinkTransfers, id: String, bytes: ByteArray, start: Int, end: Int, client: String = "a") = service.put(client, id, "bytes " + start + "-" + (end - 1) + "/" + bytes.size, bytes.copyOfRange(start, end))

    @Test fun pathsRejectTraversalLinksCaseAndLongComponentsAndNormalizeUnicode() {
        val root = paths.root("music", true)
        for (path in listOf("../a", "a/../b", "/a", "a//b", ".hidden", "a\u0000b", "曲".repeat(86), List(9) { "a" }.joinToString("/")))
            assertThrows(IllegalArgumentException::class.java) { paths.resolve("music", path) }
        File(root, "Café").mkdir()
        assertEquals(File(root, "Café"), paths.resolve("music", "Cafe\u0301"))
        expect("not_applicable") { paths.resolve("music", "CAFÉ") }
        Files.createSymbolicLink(File(root,"outside").toPath(), sandbox.root.toPath())
        assertThrows(IllegalArgumentException::class.java) { paths.resolve("music", "outside/secret") }
        assertThrows(IllegalArgumentException::class.java) { paths.existing("music", "outside/secret") }
        Files.createSymbolicLink(File(root,"broken.mp3").toPath(), File(sandbox.root,"missing").toPath())
        assertThrows(IllegalArgumentException::class.java) { paths.resolve("music", "broken.mp3", true) }
    }

    @Test fun existingMediaUsesItsExactNameForListingDownloadsQueueAndDeletion() {
        val root = paths.root("music", true)
        val folder = File(root, "Intro: (24) [1] \"Ａ\"").apply { mkdir() }
        val file = File(folder, "音楽 +%&#='\"\\:*?<>|🎵 Cafe\u0301.flac").apply { writeBytes(audio) }
        val name = Files.newDirectoryStream(folder.toPath()).use { it.single().fileName.toString() }
        val path = folder.name + "/" + name
        val page = library.list("music", folder.name, null, 1)
        assertEquals(name, page.items.single().name); assertEquals(path, page.items.single().path)
        assertTrue(Files.isSameFile(file.toPath(), File(java.net.URI(library.queueItem("music", path).url)).toPath()))
        val alternate = if (java.text.Normalizer.isNormalized(path, java.text.Normalizer.Form.NFC)) java.text.Normalizer.Form.NFD else java.text.Normalizer.Form.NFC
        expect("not_found") { paths.existing("music", java.text.Normalizer.normalize(path, alternate)) }
        val response = library.download("music", path, "bytes=0-")
        val bytes = java.io.ByteArrayOutputStream()
        try { assertEquals(206, response.status); response.stream!!(bytes) } finally { response.onWriteFinished!!() }
        assertArrayEquals(audio, bytes.toByteArray())
        for (character in "\\:*?\"<>|") expect("invalid_args") { service().create("a", song("new$character.flac")) }
        val badAlbum = LinkAlbumUpdate("Trip", listOf(LinkAlbumPhoto(hash(photo), "a:b.jpg", photo.size.toLong())), 0)
        expect("invalid_args") { albums.update("trip", "a", badAlbum.toJson()) }
        library.delete("music", path); assertFalse(file.exists())
    }

    @Test fun restartRehashesSequentialPrefixAndRetriesCommitWithoutDuplicating() {
        val first = service(); val req = song(); val id = first.create("a", req).second.getString("id")
        put(first, id, audio, 0, 5)
        val next = service()
        assertEquals(5, next.status("a", id).getInt("received"))
        val failure = assertThrows(LinkFault::class.java) { put(next, id, audio, 0, 5) }
        assertEquals("range_mismatch", failure.code); assertEquals(5L, failure.received)
        expect("not_found") { next.status("b", id) }
        put(next, id, audio, 5, audio.size)
        assertEquals(200, next.commit("a", id).first)
        assertEquals(200, service().commit("a", id).first)
        assertTrue(next.create("a", song("copy.flac")).second.getBoolean("done"))
        assertEquals(1L, library.usage("music").files)
        assertArrayEquals(audio, paths.resolve("music", req.name).readBytes())
    }

    @Test fun limitsPriorityHeaderAndDigestFailuresLeaveNoMedia() {
        val service = service(); val req = song()
        grant = false; expect("unavailable") { service.create("a", req) }; grant = true
        expect("too_large") { service.create("a", req.copy(size = (500L shl 20) + 1)) }
        free = 1024L shl 20; expect("no_space") { service.create("a", req) }; free = 9000000000L
        ambient = false; expect("busy") { service.create("a", req.copy(priority = "background")) }; ambient = true
        val id = service.create("a", req.copy(priority = "background")).second.getString("id")
        ambient = false; expect("busy") { put(service, id, audio, 0, 4) }; ambient = true
        val wrong = service.create("a", req.copy(sha256 = "b".repeat(64))).second.getString("id")
        expect("too_many_transfers") { service.create("b", req) }
        put(service, wrong, audio, 0, audio.size); expect("hash_mismatch") { service.commit("a", wrong) }; expect("not_found") { service.status("a", wrong) }
        service.cancel("a", id)
        val bad = service.create("a", req.copy(name = "bad.wav")).second.getString("id")
        put(service, bad, audio, 0, audio.size); expect("unsupported_type") { service.commit("a", bad) }
        assertEquals(0L, library.usage("music").files)
    }

    @Test fun fallbackCommitIsInvisibleBeforePublicationAndCanRecoverDuringCopy() {
        val pending = mutableListOf<Runnable>(); val service = service(null, Executor { pending.add(it) }); val req = song()
        val id = service.create("a", req).second.getString("id"); put(service, id, audio, 0, audio.size)
        assertEquals(202, service.commit("a", id).first); assertEquals("committing", service.status("a", id).getString("state"))
        val partial = File(paths.root("music"), ".thinkos-" + id + ".part"); partial.writeBytes(audio.copyOf(4))
        assertTrue(library.list("music", "", null, 10).items.isEmpty())
        val restarted = service(null); assertEquals("receiving", restarted.status("a", id).getString("state")); assertFalse(partial.exists())
        assertEquals(202, restarted.commit("a", id).first); assertEquals("done", restarted.status("a", id).getString("state"))
        assertArrayEquals(audio, paths.resolve("music", req.name).readBytes())
    }

    @Test fun albumMirrorsOnlyCreatorsManifestAndProtectsOrdinaryUploads() {
        val hash = hash(photo); val filename = hash.take(16) + ".jpg"
        val body = LinkAlbumUpdate("旅行", listOf(LinkAlbumPhoto(hash, filename, photo.size.toLong())), 0)
        assertEquals(listOf(hash), albums.update("trip", "a", body.toJson()).missing)
        expect("album_owned_by_other") { albums.update("trip", "b", body.toJson()) }
        val req = LinkTransferRequest("pictures", "", filename, photo.size.toLong(), hash, albumId = "trip")
        val service = service(); expect("album_owned_by_other") { service.create("b", req) }
        expect("not_applicable") { service.create("b", req.copy(dir = "trip", albumId = null)) }
        val id = service.create("a", req).second.getString("id"); put(service, id, photo, 0, photo.size); service.commit("a", id)
        assertTrue(albums.update("trip", "a", body.toJson()).missing.isEmpty())
        albums.update("other", "b", body.copy(items = emptyList()).toJson())
        albums.update("trip", "a", body.copy(items = emptyList(), rev = 1).toJson())
        assertFalse(paths.resolve("pictures", "trip/" + filename).exists()); assertEquals(2, albums.list().length())
        expect("too_many_items") { albums.update("trip", "a", body.copy(items = List(301) { body.items.first() }).toJson()) }
    }

    @Test fun rangesCoverOpenEndedSuffixZeroAndMalformed() {
        assertEquals(2L..7L, LinkLibrary.byteRange(8, "bytes=2-")); assertEquals(5L..7L, LinkLibrary.byteRange(8, "bytes=-3"))
        assertEquals(2L..7L, LinkLibrary.byteRange(8, "bytes=2-999")); assertNull(LinkLibrary.byteRange(8, "bytes=8-"))
        assertNull(LinkLibrary.byteRange(8, "bytes=1-0")); assertNull(LinkLibrary.byteRange(8, "bytes=1-2,5-7")); assertNull(LinkLibrary.byteRange(0, "bytes=0-"))
    }
}
