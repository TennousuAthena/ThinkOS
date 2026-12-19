package moe.kiwi.thinkos.localsend

import moe.kiwi.thinkos.update.UpdateJson
import org.json.JSONObject

/**
 * LocalSend protocol v2 as ThinkOS speaks it (docs/51-localsend.md). ThinkOS is a receiver: it answers discovery, takes
 * `prepare-upload` and `upload`, and never offers files. Everything that arrives from the network is parsed here, strictly and
 * with limits; nothing else in the package reads untrusted JSON.
 */
internal object LocalSend {
    const val PREFIX = "/api/localsend/v2/"
    const val DEFAULT_PORT = 53317
    const val GROUP = "224.0.0.167"
    const val VERSION = "2.0"
    const val MAX_PACKET_BYTES = 4096
    /** `prepare-upload` carries a preview per file; the previews are ignored but must still fit. */
    const val MAX_JSON_BYTES = 1 shl 20
    const val MAX_FILES = 100
    const val MAX_LABEL = 64
    const val MAX_FILE_ID = 128
    const val MAX_NAME = 1024
}

/** A status the receiver answers with; the message never reaches the wire. */
internal class LocalSendFault(val status: Int) : Exception("LocalSend $status")

/** What a peer says about itself, in an announcement, a `register` call or the `info` of a `prepare-upload`. */
internal data class LocalSendPeer(
    val alias: String, val version: String, val model: String?, val type: String?, val fingerprint: String,
    val port: Int, val https: Boolean, val download: Boolean, val announce: Boolean,
) {
    companion object {
        fun parse(json: JSONObject): LocalSendPeer {
            val version = json.text("version", 16)!!
            val parts = version.split('.')
            // Minor versions are additive (2.1 added the PIN, 2.2 a status code); another major would be another protocol.
            if (parts.size != 2 || parts.any { it.isEmpty() || it.length > 3 || it.any { c -> c !in '0'..'9' } } || parts[0] != "2") throw LocalSendFault(400)
            val protocol = json.text("protocol", 8, required = false) ?: "https"
            if (protocol != "http" && protocol != "https") throw LocalSendFault(400)
            val port = when (val value = json.opt("port")) {
                null, JSONObject.NULL -> LocalSend.DEFAULT_PORT
                is Int, is Long -> (value as Number).toLong().takeIf { it in 1..65535 }?.toInt() ?: throw LocalSendFault(400)
                else -> throw LocalSendFault(400)
            }
            return LocalSendPeer(
                alias = LocalSendText.label(json.text("alias", 256)!!, LocalSend.MAX_LABEL) ?: throw LocalSendFault(400),
                version = version,
                model = json.text("deviceModel", 256, required = false)?.let { LocalSendText.label(it, LocalSend.MAX_LABEL) },
                type = json.text("deviceType", 16, required = false)?.takeIf { it.all { c -> c in 'a'..'z' } },
                fingerprint = json.text("fingerprint", 128)!!.also { if (it.isEmpty() || it.any { c -> c !in '!'..'~' }) throw LocalSendFault(400) },
                port = port, https = protocol == "https",
                download = json.flag("download"), announce = json.flag("announce"),
            )
        }

        /** The packet of a multicast announcement or reply. */
        fun parsePacket(bytes: ByteArray): LocalSendPeer = try {
            if (bytes.isEmpty() || bytes.size > LocalSend.MAX_PACKET_BYTES) throw LocalSendFault(400)
            parse(UpdateJson.read(bytes, LocalSend.MAX_PACKET_BYTES))
        } catch (fault: LocalSendFault) { throw fault } catch (_: Exception) { throw LocalSendFault(400) }
    }
}

/** One file of a `prepare-upload`. The preview and the metadata of the wire format are deliberately not kept. */
internal data class LocalSendOffer(val id: String, val name: String, val size: Long, val sha256: String?)

internal class LocalSendRequest(val sender: LocalSendPeer, val offers: List<LocalSendOffer>) {
    companion object {
        fun parse(body: ByteArray): LocalSendRequest = try {
            if (body.isEmpty() || body.size > LocalSend.MAX_JSON_BYTES) throw LocalSendFault(400)
            val root = UpdateJson.read(body, LocalSend.MAX_JSON_BYTES)
            val info = root.opt("info") as? JSONObject ?: throw LocalSendFault(400)
            val files = root.opt("files") as? JSONObject ?: throw LocalSendFault(400)
            if (files.length() == 0 || files.length() > LocalSend.MAX_FILES) throw LocalSendFault(400)
            val offers = files.keys().asSequence().map { key ->
                val file = files.opt(key) as? JSONObject ?: throw LocalSendFault(400)
                if (key.isEmpty() || key.length > LocalSend.MAX_FILE_ID || key.any { it.isISOControl() }) throw LocalSendFault(400)
                if (file.text("id", LocalSend.MAX_FILE_ID, required = false)?.let { it != key } == true) throw LocalSendFault(400)
                val size = when (val value = file.opt("size")) {
                    is Int, is Long -> (value as Number).toLong().takeIf { it >= 0 } ?: throw LocalSendFault(400)
                    else -> throw LocalSendFault(400)
                }
                val digest = file.text("sha256", 64, required = false)?.lowercase(java.util.Locale.ROOT)
                if (digest != null && !SHA256.matches(digest)) throw LocalSendFault(400)
                LocalSendOffer(key, file.text("fileName", LocalSend.MAX_NAME)!!, size, digest)
            }.toList()
            LocalSendRequest(LocalSendPeer.parse(info), offers)
        } catch (fault: LocalSendFault) { throw fault } catch (_: Exception) { throw LocalSendFault(400) }

        private val SHA256 = Regex("[0-9a-f]{64}")
    }
}

/** What this device says about itself. */
internal class LocalSendSelf(val alias: String, val model: String, val fingerprint: String, val port: Int) {
    private fun base() = JSONObject().put("alias", alias).put("version", LocalSend.VERSION).put("deviceModel", model)
        .put("deviceType", "mobile").put("fingerprint", fingerprint)
    /** The answer to `GET info` and to `register`; the download API is not offered. */
    fun info(): JSONObject = base().put("download", false)
    /** The multicast announcement; `announce` asks the peers that hear it to introduce themselves. */
    fun packet(announce: Boolean): JSONObject = base().put("port", port).put("protocol", "https").put("download", false).put("announce", announce)
}

internal object LocalSendText {
    /**
     * Text a peer chose and the screen will show: control, bidirectional and zero-width characters out (they can turn one name
     * into another), blanks folded, cut at [max] characters. Null when nothing visible is left.
     */
    fun label(raw: String, max: Int): String? {
        val out = StringBuilder()
        var blank = false
        var count = 0
        var index = 0
        while (index < raw.length && count < max) {
            val code = raw.codePointAt(index)
            index += Character.charCount(code)
            val type = Character.getType(code)
            when {
                code in 0xD800..0xDFFF -> continue
                code == 0x202F || code == 0x00A0 || Character.isWhitespace(code) -> blank = out.isNotEmpty()
                type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt() || type == Character.UNASSIGNED.toInt() ||
                    type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                    type == Character.PRIVATE_USE.toInt() || code in 0x2066..0x2069 || code in 0x202A..0x202E -> continue
                else -> {
                    if (blank) { out.append(' '); count++; blank = false }
                    if (count < max) { out.appendCodePoint(code); count++ }
                }
            }
        }
        return out.toString().trim().ifEmpty { null }
    }
}

private fun JSONObject.text(key: String, max: Int, required: Boolean = true): String? {
    val value = opt(key)
    if (value == null || value == JSONObject.NULL) { if (required) throw LocalSendFault(400); return null }
    if (value !is String || value.length > max) throw LocalSendFault(400)
    return value
}

private fun JSONObject.flag(key: String): Boolean = when (val value = opt(key)) {
    null, JSONObject.NULL -> false
    is Boolean -> value
    else -> throw LocalSendFault(400)
}

/** The query of an `upload` or `cancel`: percent-decoded, bounded, and ambiguous when a name repeats. */
internal object LocalSendQuery {
    fun parse(target: String): Map<String, String> {
        val query = target.substringAfter('?', "")
        if (query.length > 1024) throw LocalSendFault(400)
        val out = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val name = decode(pair.substringBefore('='))
            val value = decode(pair.substringAfter('=', ""))
            if (name.length > 32 || value.length > 256 || out.put(name, value) != null) throw LocalSendFault(400)
        }
        return out
    }

    private fun decode(text: String): String = try { java.net.URLDecoder.decode(text, "UTF-8") } catch (_: IllegalArgumentException) { throw LocalSendFault(400) }
}
