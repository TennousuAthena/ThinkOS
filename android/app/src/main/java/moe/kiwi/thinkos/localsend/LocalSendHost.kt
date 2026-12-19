package moe.kiwi.thinkos.localsend

import android.content.Context
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.widget.Toast
import moe.kiwi.thinkos.BuildConfig
import moe.kiwi.thinkos.R
import moe.kiwi.thinkos.link.LinkIdentity
import moe.kiwi.thinkos.link.LinkLibrary
import moe.kiwi.thinkos.link.LinkMediaType
import moe.kiwi.thinkos.link.linkHex
import moe.kiwi.thinkos.link.linkMediaPaths
import moe.kiwi.thinkos.net.HttpRequest
import moe.kiwi.thinkos.net.HttpResponse
import moe.kiwi.thinkos.net.HttpServer
import moe.kiwi.thinkos.net.LocalNetworkPolicy
import moe.kiwi.thinkos.net.runNetworkTask
import moe.kiwi.thinkos.settings.SystemValues
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lets phones and computers that run LocalSend send photos, music and video to this device without anything installed here.
 * Off by default (`localsend.enabled`); never answers while the device sleeps; and nothing is stored before the person at the
 * screen says yes to that very request. Only the receiving half of the protocol exists (docs/51-localsend.md).
 */
internal class LocalSendHost(
    private val app: Context,
    private val system: SystemValues,
    private val asleep: () -> Boolean,
    private val libraryChanged: (String) -> Unit,
    /** Main thread: puts the question on the screen; false when nothing could show it. */
    private val show: () -> Boolean,
    /** Main thread: a short note on the screen; false when nothing could show it (a system toast is used then). */
    private val notice: (String, String) -> Boolean,
) {
    /** A file as the person will see it: the name it will be saved under, and its size. */
    class FileRow(val name: String, val size: Long)
    /** [skipped] files were left out (empty, or too large); [totalMillis] is how long the question stays open. */
    class PromptView(val alias: String, val files: List<FileRow>, val bytes: Long, val skipped: Int, val remainingMillis: Long, val totalMillis: Long)
    class TransferView(val alias: String, val files: Int, val done: Int, val total: Long, val received: Long, val current: String?)
    class State(val prompt: PromptView?, val transfer: TransferView?)

    private class Prompt(val alias: String, val files: List<FileRow>, val bytes: Long, val skipped: Int, val until: Long) {
        val answered = CountDownLatch(1)
        @Volatile var accepted = false
    }

    private class Running(val lan: Pair<NetworkInterface, Inet4Address>, val wanted: Int, val http: HttpServer,
                          val discovery: LocalSendDiscovery?, val lock: WifiManager.MulticastLock?)

    private val worker = Handler(HandlerThread("ThinkOS-LocalSend").apply { start() }.looper)
    private val main = Handler(Looper.getMainLooper())
    private val directory = File(app.noBackupFilesDir, "localsend")
    private val external = app.getExternalFilesDir(null)
    private val sessions = LocalSendSessions(SystemClock::elapsedRealtime)
    private val landing by lazy {
        val paths = linkMediaPaths(app)
        LocalSendLanding(paths, LinkLibrary(paths, File(app.noBackupFilesDir, "link"), libraryChanged), ::freeBytes, { system.linkReserveBytes },
            downloads = { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) },
            scan = { file -> runCatching { MediaScannerConnection.scanFile(app, arrayOf(file.path), null, null) } })
    }
    @Volatile private var running: Running? = null
    @Volatile private var self: LocalSendSelf? = null
    @Volatile private var prompt: Prompt? = null
    private var ticks = 0
    private val tick = object : Runnable {
        override fun run() {
            runNetworkTask("tick", ::log) {
                sessions.sweep()
                if (++ticks % FOLLOW_EVERY == 0) configure()
            }
            if (system.localsendEnabled || running != null) worker.postDelayed(this, TICK_MILLIS)
        }
    }

    /** Applies `localsend.enabled`, the port and the device name. Safe to call from any thread, as often as needed. */
    fun reconfigure() { worker.post { runNetworkTask("configure", ::log) { configure() }; worker.removeCallbacks(tick); if (system.localsendEnabled) worker.postDelayed(tick, TICK_MILLIS) } }

    fun shutdown() { worker.post { runNetworkTask("stop", ::log) { stop() } } }

    // ---- what the screen shows (any thread) -------------------------------------------------------------------------

    fun state(): State {
        val asking = prompt
        val session = sessions.active()
        return State(
            asking?.let { PromptView(it.alias, it.files, it.bytes, it.skipped, (it.until - SystemClock.elapsedRealtime()).coerceAtLeast(0), ASK_MILLIS) },
            session?.let { running ->
                val slot = running.slots.values.firstOrNull { it.state == LocalSendSessions.State.RECEIVING }
                    ?: running.slots.values.firstOrNull { it.state == LocalSendSessions.State.WAITING }
                TransferView(running.peer.alias, running.slots.size, running.done, running.total, running.received, slot?.let { LocalSendNames.clean(it.offer.name) })
            },
        )
    }

    /** The person's answer to the question on the screen. */
    fun answer(accept: Boolean) { prompt?.let { it.accepted = accept; it.answered.countDown() } }

    /** The person stops a running transfer. */
    fun abort() { sessions.abort() }

    // ---- lifecycle (worker thread) ----------------------------------------------------------------------------------

    private fun configure() {
        if (!system.localsendEnabled || asleep()) { stop(); return }
        val lan = LocalSendNetwork.find()
        if (lan == null) { stop(); return }
        val current = running
        if (current != null && current.lan.second == lan.second && current.wanted == system.localsendPort) return
        stop()
        start(lan)
    }

    private fun start(lan: Pair<NetworkInterface, Inet4Address>) {
        directory.mkdirs()
        val identity = LinkIdentity.load(directory, IDENTITY)
        val alias = LocalSendText.label(system.castName.ifBlank { "ThinkOS-" + identity.id.takeLast(4).uppercase(Locale.ROOT) }, LocalSend.MAX_LABEL) ?: "ThinkOS"
        val wanted = system.localsendPort
        val http = HttpServer(::accept, ::handle, ::log, listener = identity::listener, portAttempts = 5,
            bodyLimit = { method, target -> if (method == "POST" && target.substringBefore('?') == PREPARE) LocalSend.MAX_JSON_BYTES else SMALL_BODY },
            streamBody = { method, target -> method == "POST" && target.substringBefore('?') == UPLOAD },
            streamLimit = LinkMediaType.maximum("movies"),
            preflight = { method, target, _ -> if (method == "POST" && target.substringBefore('?') == UPLOAD) vet(target) else null },
            serverName = "ThinkOS-LocalSend/1", threadPrefix = "ThinkOS-LocalSend")
        val port = http.start(wanted, lan.second)
        try {
            self = LocalSendSelf(alias, Build.MODEL.orEmpty().ifBlank { "ThinkOS" }, identity.fingerprint.linkHex(), port)
            var lock: WifiManager.MulticastLock? = null
            var discovery: LocalSendDiscovery? = null
            try {
                lock = (app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("thinkos-localsend").apply { setReferenceCounted(false); acquire() }
                discovery = LocalSendDiscovery({ self }, ::accept, ::log).also { it.start(lan.first, wanted) }
            } catch (error: IOException) {
                // Without the group a phone can still reach the device by the address scan LocalSend falls back to.
                log("discovery unavailable: " + error.javaClass.simpleName)
                runCatching { lock?.release() }; lock = null; discovery = null
            }
            running = Running(lan, wanted, http, discovery, lock)
            landing.cleanup(CLEANUP_AFTER_MILLIS)
            android.util.Log.i("ThinkOS", "LocalSend on port $port")
        } catch (error: Exception) {
            self = null
            runCatching { http.stop() }
            throw error
        }
    }

    private fun stop() {
        val current = running ?: return
        running = null; self = null
        sessions.abort()
        prompt?.answered?.countDown()
        runCatching { current.discovery?.stop() }
        runCatching { current.http.stop() }
        runCatching { current.lock?.takeIf { it.isHeld }?.release() }
    }

    // ---- policy ----------------------------------------------------------------------------------------------------

    private fun accept(peer: InetAddress): Boolean =
        !asleep() && LocalNetworkPolicy.privateAddress(peer) && (BuildConfig.DEBUG || !peer.isLoopbackAddress)

    private fun freeBytes(): Long = minOf(directory.usableSpace, external?.usableSpace ?: Long.MAX_VALUE)

    private fun log(message: String) { android.util.Log.w("ThinkOS", "LocalSend $message") }

    private fun info(message: String) { android.util.Log.i("ThinkOS", "LocalSend $message") }

    // ---- requests (server threads) ---------------------------------------------------------------------------------

    private fun handle(request: HttpRequest): HttpResponse = try {
        val me = self ?: throw LocalSendFault(503)
        val path = request.target.substringBefore('?')
        if (!path.startsWith(LocalSend.PREFIX)) throw LocalSendFault(404)
        val route = path.removePrefix(LocalSend.PREFIX)
        fun only(method: String) { if (request.method != method) throw LocalSendFault(405) }
        when (route) {
            "info" -> { only("GET"); json(me.info()) }
            "register" -> { only("POST"); LocalSendPeer.parsePacket(request.body); json(me.info()) }
            "prepare-upload" -> { only("POST"); prepare(request) }
            "upload" -> { only("POST"); upload(request) }
            "cancel" -> { only("POST"); cancel(request) }
            else -> throw LocalSendFault(404)
        }
    } catch (fault: LocalSendFault) {
        HttpResponse(fault.status)
    }

    private fun json(value: JSONObject) = HttpResponse(200, listOf("Content-Type" to "application/json"), value.toString().toByteArray(Charsets.UTF_8))

    /** Before an upload's body is accepted: the session, file and token must exist. */
    private fun vet(target: String): HttpResponse? = try {
        val query = LocalSendQuery.parse(target)
        sessions.peek(query["sessionId"] ?: throw LocalSendFault(400), query["fileId"] ?: throw LocalSendFault(400), query["token"] ?: throw LocalSendFault(400))
        null
    } catch (fault: LocalSendFault) { HttpResponse(fault.status) }

    /** What happened to a question: the person's answer, or the reason there was none. */
    private enum class Answer { ACCEPTED, DECLINED, TIMED_OUT, NOT_SHOWN }
    /** Why a request was turned away without the person deciding. */
    private enum class Why { NOTHING, NO_SPACE, TIMED_OUT, NOT_SHOWN }

    /**
     * Turns a request away and says so: on the screen (what the person at the device has to see, or the sender's "rejected" is a
     * riddle) and in the log (the reason, never a file name).
     */
    private fun refuse(sender: LocalSendPeer, why: Why): Nothing {
        info("refused: " + why.name.lowercase(Locale.ROOT))
        tell(sender.alias, app.getString(when (why) {
            Why.NOTHING -> R.string.localsend_nothing
            Why.NO_SPACE -> R.string.localsend_no_space
            Why.TIMED_OUT -> R.string.localsend_timeout
            Why.NOT_SHOWN -> R.string.localsend_not_front
        }))
        throw LocalSendFault(403)
    }

    /** The OS's own banner when ThinkOS is in front; a system toast when something else is (an Android app, a dialog). */
    private fun tell(title: String, body: String) {
        main.post { if (!runCatching { notice(title, body) }.getOrDefault(false)) Toast.makeText(app, "$title\n$body", Toast.LENGTH_LONG).show() }
    }

    private fun prepare(request: HttpRequest): HttpResponse {
        if (asleep()) { info("refused: sleep mode"); throw LocalSendFault(403) }
        val parsed = LocalSendRequest.parse(request.body)
        val ticket = try { sessions.claim(request.remote, ASK_MILLIS + 5_000) } catch (fault: LocalSendFault) {
            info("refused: " + if (fault.status == 409) "busy" else "cooldown")
            throw fault
        }
        var opened = false
        var penalty = false
        try {
            val accepted = parsed.offers.mapNotNull { offer -> landing.root(offer)?.let { offer to it } }
            info("request: " + parsed.offers.size + " offered, " + accepted.size + " takeable, into " + accepted.map { it.second }.distinct().sorted())
            // Only an empty or oversize file is left out of the answer (and counted on the screen); nothing left, or no room, is a no.
            if (accepted.isEmpty()) refuse(parsed.sender, Why.NOTHING)
            if (!landing.fits(accepted.sumOf { it.first.size }) || accepted.any { !landing.writable(it.second) }) refuse(parsed.sender, Why.NO_SPACE)
            when (ask(parsed.sender, accepted.map { it.first }, parsed.offers.size - accepted.size)) {
                Answer.ACCEPTED -> info("question accepted")
                Answer.DECLINED -> { info("question declined"); penalty = true; throw LocalSendFault(403) }
                Answer.TIMED_OUT -> { penalty = true; refuse(parsed.sender, Why.TIMED_OUT) }
                Answer.NOT_SHOWN -> refuse(parsed.sender, Why.NOT_SHOWN)
            }
            val session = sessions.open(ticket, parsed.sender, accepted)
            opened = true
            prompt = null
            val files = JSONObject()
            for ((id, slot) in session.slots) files.put(id, slot.token)
            return json(JSONObject().put("sessionId", session.id).put("files", files))
        } finally {
            if (!opened) { if (penalty) sessions.decline(ticket) else sessions.release(ticket) }
            prompt = null
        }
    }

    /** Puts the question on the screen and holds this request until the person answers, the time runs out or the screen cannot ask. */
    private fun ask(sender: LocalSendPeer, offers: List<LocalSendOffer>, skipped: Int): Answer {
        val question = Prompt(sender.alias, offers.map { FileRow(LocalSendNames.clean(it.name), it.size) }, offers.sumOf { it.size }, skipped,
            SystemClock.elapsedRealtime() + ASK_MILLIS)
        prompt = question
        val shown = CompletableFuture<Boolean>()
        main.post { shown.complete(runCatching { show() }.getOrDefault(false)) }
        val visible = try { shown.get(3, TimeUnit.SECONDS) } catch (_: Exception) { false }
        if (!visible) return Answer.NOT_SHOWN
        val answered = question.answered.await(ASK_MILLIS, TimeUnit.MILLISECONDS)
        return when { !answered -> Answer.TIMED_OUT; question.accepted -> Answer.ACCEPTED; else -> Answer.DECLINED }
    }

    private fun upload(request: HttpRequest): HttpResponse {
        val query = LocalSendQuery.parse(request.target)
        val stream = request.stream ?: throw LocalSendFault(400)
        val (session, slot) = sessions.begin(query["sessionId"] ?: throw LocalSendFault(400), query["fileId"] ?: throw LocalSendFault(400),
            query["token"] ?: throw LocalSendFault(400), request.remote)
        var ok = false
        // The clock comes first (ADR-029): a long write runs at background priority.
        val before = Process.getThreadPriority(Process.myTid())
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
        try {
            if (request.headers["content-length"]?.toLongOrNull() != slot.offer.size) throw LocalSendFault(400)
            landing.land(slot, stream, { sessions.alive(session, slot) }) { sessions.progress(session, slot, it) }
            ok = true
            return HttpResponse(200)
        } catch (error: IOException) {
            log("upload failed: " + error.javaClass.simpleName)
            throw LocalSendFault(500)
        } finally {
            runCatching { Process.setThreadPriority(before) }
            if (sessions.finish(session, slot, ok)) ended(session)
        }
    }

    private fun cancel(request: HttpRequest): HttpResponse {
        val id = LocalSendQuery.parse(request.target)["sessionId"] ?: throw LocalSendFault(400)
        sessions.cancel(id, request.remote)
        return HttpResponse(200)
    }

    private fun ended(session: LocalSendSessions.Session) {
        val done = session.done
        if (done > 0) tell(session.peer.alias, app.getString(R.string.localsend_received, done.toString()))
    }

    private companion object {
        const val IDENTITY = "thinkos-localsend-identity-v1"
        const val PREPARE = LocalSend.PREFIX + "prepare-upload"
        const val UPLOAD = LocalSend.PREFIX + "upload"
        const val ASK_MILLIS = 60_000L
        const val SMALL_BODY = 4096
        const val TICK_MILLIS = 5_000L
        const val FOLLOW_EVERY = 3
        const val CLEANUP_AFTER_MILLIS = 10 * 60_000L
    }
}
