package moe.kiwi.thinkos.link

import java.util.concurrent.Executor

internal class LinkLibraryUpdates(
    private val after: (Long, () -> Unit) -> Unit,
    private val io: Executor,
    private val usage: (String) -> LinkRootUsage,
    private val notifyPlugins: (String) -> Unit,
    private val notifyPeers: (LinkLibraryEvent) -> Unit,
) {
    private class Root {
        var revision = 0L
        var published = 0L
        var scheduled = false
        var scanning = false
        var usage: LinkRootUsage? = null
    }

    private val roots = LinkMediaPaths.roots.associateWith { Root() }

    @Synchronized fun changed(root: String) {
        val state = roots.getValue(root)
        state.revision++
        state.usage = null
        if (!state.scheduled) {
            state.scheduled = true
            schedule(root, state)
        }
    }

    private fun schedule(root: String, state: Root) = after(2_000L) { publish(root, state) }

    private fun publish(root: String, state: Root) {
        val revision = synchronized(this) { state.revision }
        try {
            try { notifyPlugins(root) } finally { notifyPeers(LinkLibraryEvent("library", root)) }
        } finally {
            synchronized(this) {
                state.published = revision
                if (state.revision == revision) state.scheduled = false else schedule(root, state)
                scanIfNeeded(root, state)
            }
        }
    }

    @Synchronized fun snapshot(): LinkRootStats {
        roots.forEach(::scanIfNeeded)
        return LinkRootStats(roots.getValue("pictures").usage, roots.getValue("music").usage, roots.getValue("movies").usage)
    }

    private fun scanIfNeeded(root: String, state: Root) {
        if (state.scanning || state.usage != null || state.published != state.revision) return
        val revision = state.published
        state.scanning = true
        io.execute {
            val result = runCatching { usage(root) }.getOrNull()
            synchronized(this) {
                state.scanning = false
                if (state.revision == revision) state.usage = result else scanIfNeeded(root, state)
            }
        }
    }
}
