package moe.kiwi.thinkos.link

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinkLibraryUpdatesTest {
    @get:Rule val sandbox = TemporaryFolder()

    private class Clock {
        var now = 0L
        private val tasks = sortedMapOf<Long, MutableList<() -> Unit>>()
        fun after(delay: Long, task: () -> Unit) { tasks.getOrPut(now + delay) { mutableListOf() }.add(task) }
        fun advance(to: Long) {
            while (tasks.isNotEmpty() && tasks.firstKey() <= to) {
                now = tasks.firstKey()
                tasks.remove(now)!!.forEach { it() }
            }
            now = to
        }
    }

    @Test fun threeHundredPublishedFilesWakePluginsPeersAndStorageTogetherIncludingTheTail() {
        val clock = Clock()
        val plugins = mutableListOf<Pair<Long, Long>>()
        val peers = mutableListOf<Pair<Long, Long>>()
        val scans = mutableListOf<Pair<Long, Long>>()
        val paths = LinkMediaPaths({ File(sandbox.root, it) }, { true })
        lateinit var updates: LinkLibraryUpdates
        val library = LinkLibrary(paths, File(sandbox.root, "private")) { updates.changed(it) }
        updates = LinkLibraryUpdates(clock::after, Executor { it.run() }, { root ->
            library.usage(root).also { if (root == "pictures") scans.add(clock.now to it.files) }
        }, { root -> plugins.add(clock.now to library.usage(root).files) }, { event ->
            assertEquals("library", event.type)
            peers.add(clock.now to library.usage(event.root).files)
        })
        val directory = paths.root("pictures").also { it.mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256")
        repeat(300) { index ->
            clock.advance(index * 20L)
            val file = File(directory, "photo-" + index + ".jpg")
            val bytes = index.toString().toByteArray()
            file.writeBytes(bytes)
            library.record("pictures", file.name, digest.digest(bytes).linkHex())
            assertNull(updates.snapshot().pictures)
        }
        clock.advance(5_999)
        assertEquals(listOf(2_000L to 100L, 4_000L to 200L), plugins)
        clock.advance(10_000)
        assertEquals(listOf(2_000L to 100L, 4_000L to 200L, 6_000L to 300L), plugins)
        assertEquals(plugins, peers)
        assertEquals(plugins, scans)
        assertEquals(300L, updates.snapshot().pictures!!.files)
        repeat(300) { library.delete("pictures", "photo-" + it + ".jpg") }
        clock.advance(11_999)
        assertEquals(3, plugins.size)
        clock.advance(12_000)
        assertEquals(12_000L to 0L, plugins.last())
        assertEquals(plugins, peers)
        assertEquals(plugins, scans)
    }

    @Test fun storageStillGetsOneFreshResultWhenTheFirstScanSpansSeveralWindows() {
        val clock = Clock()
        val work = ArrayDeque<Runnable>()
        var files = 0L
        var pulses = 0
        val updates = LinkLibraryUpdates(clock::after, Executor { work.add(it) }, { LinkRootUsage(files, files) },
            { pulses++ }, {})
        repeat(3) {
            files += 100
            updates.changed("pictures")
            clock.advance(clock.now + 2_000)
        }
        assertEquals(3, pulses)
        assertEquals(1, work.size)
        work.removeFirst().run()
        assertEquals(1, work.size)
        work.removeFirst().run()
        assertTrue(work.isEmpty())
        assertEquals(300L, updates.snapshot().pictures!!.files)
    }

    @Test fun rootsHaveIndependentWindowsAndWritesDuringDeliveryOrScanGetATrailingUpdate() {
        val clock = Clock()
        val work = ArrayDeque<Runnable>()
        val notifications = mutableListOf<Pair<String, Long>>()
        val peers = mutableListOf<Pair<String, Long>>()
        val scans = mutableListOf<String>()
        lateinit var updates: LinkLibraryUpdates
        updates = LinkLibraryUpdates(clock::after, Executor { work.add(it) }, { root ->
            scans.add(root)
            if (scans.size == 1) updates.changed(root)
            LinkRootUsage(1, 1)
        }, { root ->
            notifications.add(root to clock.now)
            if (notifications.size == 1) repeat(20) { updates.changed(root) }
        }, { peers.add(it.root to clock.now) })
        updates.changed("pictures")
        clock.advance(500); updates.changed("music")
        clock.advance(2_500)
        assertEquals(listOf("pictures" to 2_000L, "music" to 2_500L), notifications)
        work.removeFirst().run()
        clock.advance(6_500)
        while (work.isNotEmpty()) work.removeFirst().run()
        assertEquals(listOf("pictures" to 2_000L, "music" to 2_500L, "pictures" to 4_000L, "music" to 4_500L), notifications)
        assertEquals(notifications, peers)
        assertEquals(listOf("music", "pictures", "music"), scans)
        assertEquals(1L, updates.snapshot().music!!.files)
    }
}
