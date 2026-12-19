package moe.kiwi.thinkos.localsend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSendNamesTest {
    @Test fun aNameIsOneSafeSegment() {
        assertEquals("passwd.png", LocalSendNames.clean("../../etc/passwd.png"))
        assertEquals("x.png", LocalSendNames.clean("..\\..\\x.png"))
        assertEquals("x.png", LocalSendNames.clean("/abs/path/x.png"))
        assertEquals("a_b_c_.jpg", LocalSendNames.clean("a:b*c?.jpg"))
        assertEquals("a_b_c_d.jpg", LocalSendNames.clean("a\"b<c>d.jpg"))
        assertEquals("hidden.jpg", LocalSendNames.clean(".hidden.jpg"))
        assertEquals("a_b.jpg", LocalSendNames.clean("a\u0000b.jpg"))
        assertEquals("a_b.jpg", LocalSendNames.clean("a|b.jpg"))
        assertEquals("_x.png", LocalSendNames.clean("\uD800x.png"))
        assertEquals("🎵 live.mp3", LocalSendNames.clean("🎵 live.mp3"))
        assertEquals("Café.jpg", LocalSendNames.clean("Café.jpg"))
        for (empty in listOf("", " ", "...", ". .", "/", "a/")) assertEquals("file", LocalSendNames.clean(empty))
    }

    @Test fun everyCleanNameIsAcceptedByTheMediaPaths() {
        val samples = listOf("../../x.png", "a:b?.jpg", ".h", "", "曲".repeat(200) + ".flac", "a".repeat(400) + ".jpeg", "x".repeat(300), "𐀀.png", "a\u202eb.mp3")
        for (sample in samples) {
            val name = LocalSendNames.clean(sample)
            assertTrue(name, name.toByteArray(Charsets.UTF_8).size <= 255)
            assertEquals(name, moe.kiwi.thinkos.link.LinkMediaPaths.segment(name))
        }
    }

    @Test fun aLongNameKeepsItsExtensionAndItsCharacters() {
        val long = LocalSendNames.clean("a".repeat(400) + ".jpeg")
        assertTrue(long.endsWith(".jpeg")); assertEquals(255, long.toByteArray(Charsets.UTF_8).size)
        val cjk = LocalSendNames.clean("曲".repeat(200) + ".flac")
        assertTrue(cjk.endsWith(".flac")); assertTrue(cjk.toByteArray(Charsets.UTF_8).size <= 255)
        assertEquals(cjk, String(cjk.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    @Test fun theLibraryIsChosenByExtensionOnlyWhenThePlayerCanUseTheFile() {
        assertEquals("pictures", LocalSendNames.root("a.JPG")); assertEquals("pictures", LocalSendNames.root("a.webp"))
        assertEquals("music", LocalSendNames.root("a.mp3")); assertEquals("music", LocalSendNames.root("a.flac"))
        assertEquals("movies", LocalSendNames.root("a.mkv")); assertEquals("movies", LocalSendNames.root("a.mp4"))
        for (other in listOf("a.heic", "a.exe", "a.apk", "a.zip", "a.pdf", "a", "a.", ".jpg.exe", "a.jpg.exe")) assertNull(other, LocalSendNames.root(other))
    }

    @Test fun aTakenNameGetsACounterBeforeItsExtension() {
        assertEquals("a.jpg", LocalSendNames.unique("a.jpg") { false })
        assertEquals("a (2).jpg", LocalSendNames.unique("a.jpg") { it == "a.jpg" })
        assertEquals("a (4).jpg", LocalSendNames.unique("a.jpg") { it in setOf("a.jpg", "a (2).jpg", "a (3).jpg") })
        val long = LocalSendNames.clean("a".repeat(300) + ".jpg")
        val next = LocalSendNames.unique(long) { it == long }
        assertTrue(next.endsWith(" (2).jpg")); assertTrue(next.toByteArray(Charsets.UTF_8).size <= 255)
        assertEquals(500, assertThrows(LocalSendFault::class.java) { LocalSendNames.unique("a.jpg") { true } }.status)
    }
}
