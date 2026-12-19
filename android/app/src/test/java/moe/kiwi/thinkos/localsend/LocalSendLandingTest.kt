package moe.kiwi.thinkos.localsend

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import moe.kiwi.thinkos.link.LinkLibrary
import moe.kiwi.thinkos.link.LinkMediaPaths
import moe.kiwi.thinkos.link.linkHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalSendLandingTest {
    @get:Rule val sandbox = TemporaryFolder()
    private var free = 10_000_000_000L
    private var reserve = 1_000_000L
    private val changed = mutableListOf<String>()
    private val paths by lazy { LinkMediaPaths({ File(sandbox.root, it) }, { true }) }
    private val scanned = mutableListOf<File>()
    private val landing by lazy { LocalSendLanding(paths, LinkLibrary(paths, File(sandbox.root, "private")) { changed += it }, { free }, { reserve }, { File(sandbox.root, "Download") }, { scanned += it }) }
    private val png = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10) + ByteArray(200_000) { (it * 31).toByte() }
    private val flac = "fLaC".toByteArray() + ByteArray(3000) { it.toByte() }
    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).linkHex()
    private fun slot(name: String, data: ByteArray, sha: String? = hash(data), root: String? = null) =
        LocalSendSessions.Slot(LocalSendOffer("id", name, data.size.toLong(), sha), root ?: landing.root(LocalSendOffer("id", name, data.size.toLong(), sha))!!, "token").also { it.state = LocalSendSessions.State.RECEIVING }
    private fun fault(status: Int, action: () -> Any?) = assertEquals(status, assertThrows(LocalSendFault::class.java) { action() }.status)
    private fun leftovers() = listOf("pictures", "music", "movies").flatMap { File(sandbox.root, it).listFiles()?.toList().orEmpty() }.filter { it.name.startsWith(".") }
    private fun land(slot: LocalSendSessions.Slot, data: InputStream, alive: () -> Boolean = { true }, progress: (Long) -> Unit = {}) = landing.land(slot, data, alive, progress)

    @Test fun aFileArrivesWholeNamedAndRegistered() {
        val seen = mutableListOf<Long>()
        val name = land(slot("Holiday 1.png", png), ByteArrayInputStream(png), progress = { seen += it })
        assertEquals("Holiday 1.png", name)
        assertArrayEquals(png, File(sandbox.root, "pictures/Holiday 1.png").readBytes())
        assertEquals(png.size.toLong(), seen.last()); assertTrue(seen.zipWithNext().all { it.first < it.second })
        assertEquals(listOf("pictures"), changed)
        assertTrue(leftovers().isEmpty())
    }

    @Test fun aSecondFileWithTheSameNameNeverReplacesTheFirst() {
        val other = png.copyOf().also { it[100] = 1 }
        assertEquals("a.png", land(slot("a.png", png), ByteArrayInputStream(png)))
        assertEquals("a (2).png", land(slot("a.png", other), ByteArrayInputStream(other)))
        assertArrayEquals(png, File(sandbox.root, "pictures/a.png").readBytes())
        assertArrayEquals(other, File(sandbox.root, "pictures/a (2).png").readBytes())
    }

    @Test fun aNameThatDiffersOnlyByCaseIsTakenToo() {
        land(slot("a.png", png), ByteArrayInputStream(png))
        assertEquals("A (2).png", land(slot("A.png", png), ByteArrayInputStream(png)))
        assertEquals(setOf("a.png", "A (2).png"), File(sandbox.root, "pictures").list()!!.toSet())
    }

    @Test fun theNameFromThePhoneIsNeverAPath() {
        assertEquals("evil.png", land(slot("../../outside/evil.png", png), ByteArrayInputStream(png)))
        assertTrue(File(sandbox.root, "pictures/evil.png").isFile)
        assertFalse(File(sandbox.root.parentFile, "outside").exists())
        assertEquals("a_b.flac", land(slot("a:b.flac", flac), ByteArrayInputStream(flac)))
        assertTrue(File(sandbox.root, "music/a_b.flac").isFile)
    }

    @Test fun aWrongHashLeavesNothingBehind() {
        fault(422) { land(slot("a.png", png, sha = hash(png.copyOf().also { it[50] = 9 })), ByteArrayInputStream(png)) }
        assertTrue(File(sandbox.root, "pictures").list()!!.isEmpty()); assertTrue(changed.isEmpty())
    }

    @Test fun contentThatIsNotWhatItsNameSaysIsRefused() {
        val fake = "MZ not an image".toByteArray() + ByteArray(100)
        fault(422) { land(slot("a.png", fake), ByteArrayInputStream(fake)) }
        fault(422) { land(slot("a.flac", png), ByteArrayInputStream(png)) }
        assertTrue(File(sandbox.root, "pictures").list()!!.isEmpty()); assertTrue(File(sandbox.root, "music").list()!!.isEmpty())
    }

    @Test fun aBodyThatEndsEarlyOrKeepsGoingIsNotAFile() {
        val cut = ByteArrayInputStream(png, 0, png.size - 1)
        assertThrows(IOException::class.java) { land(slot("a.png", png), cut) }
        assertTrue(File(sandbox.root, "pictures").list()!!.isEmpty())
        // Only the declared size is read, whatever is behind it.
        val longer = png + ByteArray(50)
        val input = ByteArrayInputStream(longer)
        land(slot("b.png", png), input)
        assertEquals(50, input.available())
        assertEquals(png.size.toLong(), File(sandbox.root, "pictures/b.png").length())
    }

    @Test fun aCancelledTransferStopsWritingAndCleansUp() {
        var reads = 0
        val source = object : InputStream() {
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int { reads++; return minOf(len, 1000).also { java.util.Arrays.fill(b, off, off + it, 1) } }
        }
        fault(409) { land(slot("a.png", png), source, alive = { reads < 3 }) }
        assertTrue(reads in 3..4)
        assertTrue(File(sandbox.root, "pictures").list()!!.isEmpty())
    }

    @Test fun theReserveIsKeptWhileWriting() {
        assertTrue(landing.fits(1_000_000)); assertFalse(landing.fits(free))
        val big = ByteArray(9 shl 20) { 7 }.also { System.arraycopy(png, 0, it, 0, 8) }
        free = reserve + (4 shl 20)
        fault(500) { land(slot("big.png", big, sha = null), object : InputStream() {
            var sent = 0
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int { val n = minOf(len, big.size - sent); System.arraycopy(big, sent, b, off, n); sent += n; free -= n; return if (n == 0) -1 else n }
        }) }
        assertTrue(File(sandbox.root, "pictures").list()!!.isEmpty())
    }

    @Test fun whatIsWorthTakingIsDecidedFromTheOffer() {
        fun offer(name: String, size: Long) = LocalSendOffer("a", name, size, null)
        assertEquals("pictures", landing.root(offer("a.png", 1))); assertEquals("music", landing.root(offer("a.mp3", 1)))
        assertEquals("movies", landing.root(offer("../x/a.mkv", 1)))
        assertEquals("pictures", landing.root(offer("a.png", 30L shl 20)))
        // Anything else is a plain file for the Download folder, including what the gallery cannot show.
        for (other in listOf("a.exe", "a.heic", "IMG_1.HEIC", "a.pdf", "a.zip", "a", "a.", ".jpg.exe", "a.png.exe", "report.docx", "a.apk"))
            assertEquals(other, "downloads", landing.root(offer(other, 10)))
        // A photo above the gallery's limit is still a file.
        assertEquals("downloads", landing.root(offer("a.png", (30L shl 20) + 1)))
        // Only nothing, or too much, is turned away.
        assertNull(landing.root(offer("a.png", 0))); assertNull(landing.root(offer("a.pdf", 0)))
        assertEquals("downloads", landing.root(offer("a.pdf", 4_000_000_000L)))
        assertNull(landing.root(offer("a.pdf", 4_000_000_001L)))
    }

    @Test fun anyFileLandsInTheDownloadFolderAsItIs() {
        val pdf = "%PDF-1.4 ".toByteArray() + ByteArray(5000) { it.toByte() }
        assertEquals("report.pdf", land(slot("report.pdf", pdf), ByteArrayInputStream(pdf)))
        assertArrayEquals(pdf, File(sandbox.root, "Download/report.pdf").readBytes())
        assertEquals(listOf("report.pdf"), scanned.map { it.name })
        assertTrue(changed.isEmpty()) // not a media library: no library event
        assertTrue(File(sandbox.root, "Download").listFiles()!!.none { it.name.startsWith(".") })
    }

    @Test fun aPhotoTheGalleryCannotShowIsKeptAsAFile() {
        val heic = ByteArray(2000) { (it * 7).toByte() } // a plain file is not judged by its content
        assertEquals("IMG_1234.HEIC", land(slot("IMG_1234.HEIC", heic), ByteArrayInputStream(heic)))
        assertArrayEquals(heic, File(sandbox.root, "Download/IMG_1234.HEIC").readBytes())
        assertTrue(File(sandbox.root, "pictures").list().orEmpty().isEmpty())
    }

    @Test fun downloadsNeverReplaceAndNeverEscapeTheFolder() {
        val a = ByteArray(100) { 1 }; val b = ByteArray(100) { 2 }
        assertEquals("x.zip", land(slot("x.zip", a), ByteArrayInputStream(a)))
        assertEquals("x (2).zip", land(slot("x.zip", b), ByteArrayInputStream(b)))
        assertEquals("evil.zip", land(slot("../../evil.zip", a), ByteArrayInputStream(a)))
        assertTrue(File(sandbox.root, "Download/evil.zip").isFile); assertFalse(File(sandbox.root.parentFile, "evil.zip").exists())
        assertArrayEquals(a, File(sandbox.root, "Download/x.zip").readBytes()); assertArrayEquals(b, File(sandbox.root, "Download/x (2).zip").readBytes())
    }

    @Test fun aWrongHashOrAShortBodyLeavesNothingInDownloads() {
        val data = ByteArray(300) { 3 }
        fault(422) { land(slot("a.pdf", data, sha = hash(data.copyOf().also { it[0] = 9 })), ByteArrayInputStream(data)) }
        assertThrows(IOException::class.java) { land(slot("a.pdf", data), ByteArrayInputStream(data, 0, 299)) }
        assertTrue(File(sandbox.root, "Download").list()!!.isEmpty()); assertTrue(scanned.isEmpty())
    }

    @Test fun aPictureStillHasToBeAPictureButAPlainFileIsNotJudged() {
        val notAPicture = "MZ not an image".toByteArray() + ByteArray(100)
        fault(422) { land(slot("a.png", notAPicture), ByteArrayInputStream(notAPicture)) }
        assertEquals("a.bin", land(slot("a.bin", notAPicture), ByteArrayInputStream(notAPicture)))
    }

    @Test fun writableSaysWhetherAPlaceCanBeUsed() {
        assertTrue(landing.writable("downloads")); assertTrue(landing.writable("music"))
        val noFolder = LocalSendLanding(paths, LinkLibrary(paths, File(sandbox.root, "private2")) {}, { free }, { reserve }, { null })
        assertFalse(noFolder.writable("downloads"))
        val readOnly = LocalSendLanding(LinkMediaPaths({ File(sandbox.root, it) }, { it == "pictures" }), LinkLibrary(paths, File(sandbox.root, "private3")) {}, { free }, { reserve }, { File(sandbox.root, "Download") })
        assertFalse(readOnly.writable("music")); assertTrue(readOnly.writable("pictures"))
    }

    @Test fun leftoverPartFilesInDownloadsAreSweptToo() {
        val folder = File(sandbox.root, "Download").apply { mkdirs() }
        val old = File(folder, ".thinkos-ls-old.part").apply { writeText("x"); setLastModified(1_000) }
        val keep = File(folder, "report.pdf").apply { writeText("x"); setLastModified(1_000) }
        landing.cleanup(60_000)
        assertFalse(old.exists()); assertTrue(keep.exists())
    }

    @Test fun leftoverPartFilesOfACrashAreSweptAfterAWhile() {
        val pictures = File(sandbox.root, "pictures").apply { mkdirs() }
        val old = File(pictures, ".thinkos-ls-old.part").apply { writeText("x"); setLastModified(1_000) }
        val fresh = File(pictures, ".thinkos-ls-new.part").apply { writeText("x") }
        val keep = File(pictures, "photo.png").apply { writeBytes(png); setLastModified(1_000) }
        val other = File(pictures, ".thinkos-other.part").apply { writeText("x"); setLastModified(1_000) }
        landing.cleanup(60_000)
        assertFalse(old.exists()); assertTrue(fresh.exists()); assertTrue(keep.exists()); assertTrue(other.exists())
    }
}
