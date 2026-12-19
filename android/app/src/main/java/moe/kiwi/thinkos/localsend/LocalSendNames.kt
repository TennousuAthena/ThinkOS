package moe.kiwi.thinkos.localsend

import moe.kiwi.thinkos.link.LinkMediaType
import java.text.Normalizer

/** Which library a file goes to and what it is called there. A peer's file name is a suggestion, never a path. */
internal object LocalSendNames {
    /** `pictures`, `music` or `movies` by the extension the media library accepts, or null for anything else. */
    fun root(name: String): String? = listOf("pictures", "music", "movies").firstOrNull { LinkMediaType.allowed(it, name) }

    /**
     * A single safe segment: no directory part (either separator), no control or reserved characters, no leading dot, at most
     * 255 UTF-8 bytes with the extension kept. Always the same output for the same input, and never empty.
     */
    fun clean(raw: String): String {
        val base = Normalizer.normalize(raw, Normalizer.Form.NFC).substringAfterLast('/').substringAfterLast('\\')
        val out = StringBuilder()
        var index = 0
        while (index < base.length) {
            val code = base.codePointAt(index)
            index += Character.charCount(code)
            val reserved = code < 0x20 || code == 0x7f || code in 0x80..0x9f || code in 0xD800..0xDFFF || code in 0x2028..0x202E ||
                code in 0x2066..0x2069 || code == 0xFEFF || (code < 0x80 && code.toChar() in "\\/:*?\"<>|")
            out.appendCodePoint(if (reserved) '_'.code else code)
        }
        // No hidden files, and nothing a file system treats as a trailing blank.
        val name = out.toString().trim { it == '.' || it.isWhitespace() }
        if (name.isEmpty()) return "file"
        return fit(name)
    }

    private fun size(value: String) = value.toByteArray(Charsets.UTF_8).size

    /** [text] cut from the end, one character at a time, until it is at most [bytes] UTF-8 bytes. */
    private fun cut(text: String, bytes: Int): String {
        var out = text
        while (out.isNotEmpty() && size(out) > bytes) out = out.substring(0, out.offsetByCodePoints(out.length, -1))
        return out
    }

    private fun fit(name: String): String {
        if (size(name) <= MAX_BYTES) return name
        val dot = name.lastIndexOf('.')
        val extension = if (dot > 0 && size(name.substring(dot)) <= 16) name.substring(dot) else ""
        return cut(name.substring(0, name.length - extension.length), MAX_BYTES - size(extension)).ifEmpty { "file" } + extension
    }

    /** `name`, then `name (2)`, `name (3)`… with the extension kept at the end; [taken] says which candidates are in use. */
    fun unique(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.')
        val extension = if (dot > 0 && size(name.substring(dot)) <= 16) name.substring(dot) else ""
        val stem = name.substring(0, name.length - extension.length)
        for (count in 2..10_000) {
            // The counter is what makes the name different, so it is the stem that gives way when the name is long.
            val tail = " ($count)$extension"
            val candidate = cut(stem, MAX_BYTES - size(tail)).ifEmpty { "file" } + tail
            if (!taken(candidate)) return candidate
        }
        throw LocalSendFault(500)
    }

    private const val MAX_BYTES = 255
}
