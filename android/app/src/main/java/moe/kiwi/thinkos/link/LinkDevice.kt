package moe.kiwi.thinkos.link

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import moe.kiwi.thinkos.core.Mode
import moe.kiwi.thinkos.core.Store
import moe.kiwi.thinkos.media.MediaEngine
import moe.kiwi.thinkos.ui.DeviceLevels
import org.json.JSONObject
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

internal fun String.linkClip(maxBytes: Int): String {
    if (toByteArray(Charsets.UTF_8).size <= maxBytes) return this
    var end = 0
    var length = 0
    while (end < this.length) {
        val point = codePointAt(end)
        val width = when { point < 128 -> 1; point < 2048 -> 2; point <= 65535 -> 3; else -> 4 }
        if (length + width > maxBytes) break
        length += width; end += Character.charCount(point)
    }
    return substring(0, end)
}

internal class LinkDeviceRuntime(private val app: Context, private val store: Store, private val media: MediaEngine,
                         private val levels: DeviceLevels, private val inventory: () -> Map<String, Any?>,
                         private val identify: (String) -> Unit, private val readArt: (String, String) -> ByteArray?,
                         private val wake: () -> Unit, private val mode: (String) -> Boolean, private val page: (String) -> Boolean,
                         private val alert: (String, String, Boolean) -> Unit, private val capture: () -> java.util.concurrent.CompletableFuture<android.graphics.Bitmap?>?,
                         private val pluginCommands: () -> List<String>, private val pluginCommand: (String, JSONObject, String) -> Unit) {
    private val commands = listOf("device.identify", "media.toggle", "media.play", "media.pause", "media.next", "media.prev", "media.seek", "media.volume",
        "display.brightness", "display.wake", "mode.set", "page.go", "alert.show", "media.queue")
    private val alertTimes = android.util.LruCache<String, Long>(LinkLimits.clients)
    var storage: (() -> LinkStorageSpace)? = null
    val model: String get() = Build.DEVICE.lowercase(java.util.Locale.ROOT)
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private var previous: LinkState? = null
    private var artKey: Pair<String, String>? = null
    private var artRevision = 0L
    private var cached: LinkApi.Art? = null
    private var artChecked = false
    private var artCheckedAt = 0L

    private fun <T> ui(run: () -> T): T {
        if (Looper.myLooper() == main.looper) return run()
        val job = FutureTask(run)
        main.post(job)
        try { return job.get(2, TimeUnit.SECONDS) }
        catch (error: ExecutionException) { throw error.cause ?: error }
        catch (timeout: java.util.concurrent.TimeoutException) { job.cancel(false); throw LinkFault(503, "unavailable") }
    }

    fun info(hello: LinkHello): LinkDevice {
        val display = app.resources.displayMetrics
        val data = inventory()["inventory"] as? Map<*, *>
        val modules = (data?.get("modules") as? List<*>).orEmpty().mapNotNull { entry ->
            val item = entry as? Map<*, *> ?: return@mapNotNull null
            val version = (item["installed_code"] as? Number)?.toLong()?.takeIf { it > 0 } ?: return@mapNotNull null
            LinkModule(item["id"] as? String ?: return@mapNotNull null, version.toString())
        }
        return LinkDevice(hello.deviceId, hello.name, model, hello.apk, hello.api,
            LinkScreen(display.widthPixels.toLong(), display.heightPixels.toLong(), display.densityDpi.toLong()), modules,
            listOf("pair.qr", "pair.sas", "events", "commands", "transfer", "library", "albums", "storage", "settings", "location", "deck", "plugins", "update", "diagnostics", "backup"), commands + pluginCommands())
    }

    @Synchronized fun snapshot(connected: Int): LinkState {
        val (raw, embedded) = ui { media.snapshot() to media.currentArtwork(LinkLimits.artBytes) }
        val current = store.current
        val count = (raw["count"] as? Number)?.toLong() ?: 0L
        val key = (raw["owner"] as? String).orEmpty() to (raw["art"] as? String).orEmpty()
        val nextKey = if (embedded != null) key.first to ("embedded:" + System.identityHashCode(embedded)) else key.takeIf { count > 0 && it.second.isNotEmpty() }
        if (artKey != nextKey) { artKey = nextKey; cached = null; artChecked = false }
        if (nextKey != null && (!artChecked || (cached == null && SystemClock.elapsedRealtime() - artCheckedAt >= 5000))) loadCover(nextKey, embedded)
        val playing = if (count == 0L) null else LinkMedia(
            when (val status = raw["status"]) { "reconnecting" -> "buffering"; "playing", "paused", "buffering", "error" -> status as String; else -> "idle" },
            raw["kind"].toString(), (raw["title"] as? String).orEmpty().linkClip(240), (raw["artist"] as? String).orEmpty().linkClip(240),
            (raw["album"] as? String).orEmpty().linkClip(240), cached?.revision,
            (raw["position"] as Number).toLong(), (raw["duration"] as Number).toLong(), raw["live"] == true, (raw["index"] as Number).toLong(), count)
        val observed = storage?.invoke()
        val prevSpace = previous?.storage
        val stable = if (observed != null && prevSpace != null && observed.reserveBytes == prevSpace.reserveBytes &&
            kotlin.math.abs(observed.freeBytes - prevSpace.freeBytes) <= prevSpace.freeBytes / 100) prevSpace else observed
        val next = LinkState(previous?.rev ?: 0, current.attention.name, current.mode.name.lowercase(java.util.Locale.ROOT),
            if (current.theme.name == "LIGHT") "LIGHT" else "DARK", current.deck.page,
            LinkVolume((levels.volume * 100).roundToLong(), audio.isStreamMute(AudioManager.STREAM_MUSIC)),
            LinkBrightness((levels.brightness * 100).roundToLong()), playing, LinkConnectionCount(connected.toLong()), stable)
        if (previous != next) previous = next.copy(rev = next.rev + 1)
        return previous!!
    }

    private fun loadCover(key: Pair<String, String>, embedded: ByteArray?) {
        artChecked = true; artCheckedAt = SystemClock.elapsedRealtime()
        val bytes = embedded ?: runCatching { readArt(key.first, key.second) }.getOrNull() ?: return
        val type = when {
            bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(-119,80,78,71,13,10,26,10)) -> "image/png"
            bytes.size >= 3 && bytes[0] == (-1).toByte() && bytes[1] == (-40).toByte() && bytes[2] == (-1).toByte() -> "image/jpeg"
            bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
            else -> return
        }
        if (bytes.size <= LinkLimits.artBytes) cached = LinkApi.Art(++artRevision, type, bytes)
    }

    @Synchronized fun art(): LinkApi.Art? {
        snapshot(previous?.clients?.connected?.toInt() ?: 0)
        return cached
    }

    fun backgroundAllowed() = ui {
        val state = media.snapshot()
        val playing = state["status"] in setOf("playing", "buffering", "reconnecting")
        store.current.attention.name in setOf("AMBIENT", "ASLEEP") && !(playing && (state["kind"] == "video" || state["owner"].toString().startsWith("cast:")))
    }
    fun queue(items: List<moe.kiwi.thinkos.media.MediaEntry>, start: Int) = ui {
        if (store.current.mode == Mode.SLEEP) throw LinkFault(409, "not_applicable")
        media.load("player", items, moe.kiwi.thinkos.media.MediaOptions(index = start))
    }
    fun screenshot(): ByteArray {
        val pending = ui(capture) ?: throw LinkFault(409, "not_applicable")
        val bitmap = try { pending.get(2, TimeUnit.SECONDS) } catch (error: java.util.concurrent.TimeoutException) {
            if (!pending.cancel(false)) pending.getNow(null)?.recycle()
            throw LinkFault(503, "unavailable")
        } ?: throw LinkFault(409, "not_applicable")
        return try { java.io.ByteArrayOutputStream().use { out ->
            if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)) throw LinkFault(503, "unavailable")
            out.toByteArray()
        } } finally { bitmap.recycle() }
    }
    fun extra(request: LinkCommand, client: String): Boolean {
        val args = request.args
        if (request.target.startsWith("plugin.")) { pluginCommand(request.target.removePrefix("plugin."), args, client); return true }
        return ui {
            when (request.target) {
                "display.brightness" -> { require(args.length() == 1); levels.brightness = wireInt(args.get("level"), 0, 100) / 100f }
                "display.wake" -> { require(args.length() == 0); if (store.current.mode == Mode.SLEEP) throw LinkFault(409, "not_applicable"); wake() }
                "mode.set" -> { require(args.length() == 1); val value = wireString(args.get("mode"), allowed = setOf("day", "redshift", "sleep", "auto")); if (!mode(value)) throw LinkFault(409, "not_applicable") }
                "page.go" -> { require(args.length() == 1); if (!page(wireString(args.get("page"), 1, 255))) throw LinkFault(404, "not_found") }
                "alert.show" -> {
                    require(args.length() == 3); val title = wireString(args.get("title"), 1, 80); val body = wireString(args.get("body"), maxBytes = 400)
                    val level = wireString(args.get("level"), allowed = setOf("info", "urgent")); val now = SystemClock.elapsedRealtime()
                    alertTimes.get(client)?.let { if (now - it < 2000) throw LinkFault(429, "cooldown", 2000 - now + it) }; alertTimes.put(client, now)
                    LinkHistory.add("alert." + level)
                    if (store.current.mode != Mode.SLEEP) {
                        val ambient = store.current.attention.name in setOf("AMBIENT", "ASLEEP")
                        if (ambient && level == "urgent") wake()
                        alert(title, body, ambient)
                    }
                }
                else -> return@ui false
            }
            true
        }
    }
    fun command(request: LinkCommand, name: String) = ui {
        val target = request.target
        if (target !in commands) throw LinkFault(404, "unknown_target")
        fun integer(key: String, max: Long): Long = try { wireInt(request.args.get(key), 0, max) }
            catch (invalid: Exception) { throw LinkFault(400, "invalid_args") }
        if (request.args.length() != (if (target in setOf("media.seek", "media.volume")) 1 else 0)) throw LinkFault(400, "invalid_args")
        val value = when (target) { "media.seek" -> integer("positionMs", Long.MAX_VALUE); "media.volume" -> integer("level", 100); else -> 0L }
        if (store.current.mode == Mode.SLEEP && target !in setOf("media.pause", "media.volume")) throw LinkFault(409, "not_applicable")
        val current = media.snapshot()
        if (target !in setOf("device.identify", "media.volume") && (current["count"] as Number).toInt() == 0) throw LinkFault(409, "not_applicable")
        when (target) {
            "device.identify" -> identify(name)
            "media.volume" -> levels.volume = value/100f
            "media.toggle" -> if (current["status"] == "playing") media.pause() else media.play()
            "media.play" -> media.play()
            "media.pause" -> media.pause()
            "media.next" -> media.next()
            "media.prev" -> media.prev()
            "media.seek" -> if (current["seekable"] == true) media.seek(value) else throw LinkFault(409, "not_applicable")
        }
        Unit
    }
}
