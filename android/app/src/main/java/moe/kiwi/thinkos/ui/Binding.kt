package moe.kiwi.thinkos.ui

import moe.kiwi.thinkos.i18n.Formats
import moe.kiwi.thinkos.tz.ZoneFormat
import moe.kiwi.thinkos.tz.Zones
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Templates are parsed once at view compilation, never on a state update.
 *
 *  - `{{path | format}}` reads plugin state; formats are an allow-list, not expressions
 *  - `@key` (the whole text) or `{{@key}}` reads the plugin's own translated strings
 *  - `time` and `date` formats accept named formats (`@time`, `@dateFull`) so output follows the
 *    system locale and 12/24-hour setting, and render in the device's own time zone
 */
object Binding {
    private val NO_STRINGS: (String) -> String? = { null }
    private val ALL_PATHS: Set<String> = setOf("")
    private const val COMPILE_CACHE_LIMIT = 512
    private val compileCache = object : LinkedHashMap<String, Template>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Template>): Boolean =
            size > COMPILE_CACHE_LIMIT
    }

    class Template internal constructor(private val parts: List<Part>) {
        val dependencies: Set<String> = parts.mapNotNull { it.path }.toSet()
        private val depArray: Array<String> = dependencies.toTypedArray()
        private val singlePart: Part? = if (parts.size == 1) parts[0] else null

        fun affected(paths: Set<String>): Boolean = anyAffected(depArray, paths)

        fun render(state: JSONObject, variant: String, strings: (String) -> String? = NO_STRINGS, item: JSONObject? = null): String {
            singlePart?.let { return it.render(state, variant, strings, item) }
            if (parts.isEmpty()) return ""
            return buildString {
                for (i in parts.indices) append(parts[i].render(state, variant, strings, item))
            }
        }
    }

    internal class Part(val literal: String?, val path: String?, val formats: List<(Any?) -> Any?>, val reference: String? = null) {
        private val isVariant = path == "variant"
        private val itemOnly = path?.startsWith('.') == true
        private val segments: Array<String> = when {
            path == null || isVariant -> emptyArray()
            itemOnly -> path.substring(1).split('.').toTypedArray()
            else -> path.split('.').toTypedArray()
        }
        private val indices: IntArray = IntArray(segments.size) { segments[it].toIntOrNull() ?: -1 }

        fun render(state: JSONObject, variant: String, strings: (String) -> String?, item: JSONObject?): String {
            literal?.let { return it }
            reference?.let { return strings(it) ?: it }          // a missing translation shows its key
            var value: Any? = when {
                isVariant -> variant
                itemOnly -> item?.let { lookupSegments(it, segments, indices) }
                else -> item?.let { lookupSegments(it, segments, indices) } ?: lookupSegments(state, segments, indices)
            }
            for (i in formats.indices) value = formats[i](value)
            return if (value == null || value == JSONObject.NULL) "" else value.toString()
        }
    }

    internal fun pathMatches(path: String, changed: String): Boolean {
        if (changed.isEmpty() || path == changed) return true
        val pLen = path.length
        val cLen = changed.length
        return (pLen > cLen && path[cLen] == '.' && path.startsWith(changed)) ||
            (cLen > pLen && changed[pLen] == '.' && changed.startsWith(path))
    }

    internal fun anyAffected(deps: Array<String>, paths: Set<String>): Boolean {
        if (deps.isEmpty() || paths.isEmpty()) return false
        if ("" in paths) return true
        for (i in deps.indices) {
            val dep = deps[i]
            for (changed in paths) {
                if (pathMatches(dep, changed)) return true
            }
        }
        return false
    }

    fun compile(template: String): Template {
        synchronized(compileCache) {
            compileCache[template]?.let { return it }
        }
        val compiled = compileUncached(template)
        synchronized(compileCache) {
            compileCache[template] = compiled
        }
        return compiled
    }

    private fun compileUncached(template: String): Template {
        if (template.startsWith("@") && !template.startsWith("@@") && "{{" !in template) {
            return Template(listOf(Part(null, null, emptyList(), reference = template.substring(1))))
        }
        val parts = mutableListOf<Part>()
        var offset = 0
        while (offset < template.length) {
            val start = template.indexOf("{{", offset)
            val end = if (start >= 0) template.indexOf("}}", start + 2) else -1
            if (start < 0 || end < 0) { parts += Part(literalText(template.substring(offset), offset == 0), null, emptyList()); break }
            if (start > offset) parts += Part(literalText(template.substring(offset, start), offset == 0), null, emptyList())
            val expression = template.substring(start + 2, end).split('|').map(String::trim)
            val head = expression.first()
            parts += if (head.startsWith("@")) Part(null, null, emptyList(), reference = head.substring(1))
                     else Part(null, head, expression.drop(1).map(::formatter))
            offset = end + 2
        }
        return Template(parts)
    }

    /** `@@x` is the escaped literal `@x`, but only at the very start of a template. */
    private fun literalText(text: String, atStart: Boolean) = if (atStart && text.startsWith("@@")) text.substring(1) else text

    private fun asFiniteDouble(value: Any?): Double? = when (value) {
        is Number -> value.toDouble().takeIf(Double::isFinite)
        null, JSONObject.NULL -> null
        else -> value.toString().toDoubleOrNull()?.takeIf(Double::isFinite)
    }

    private fun formatter(spec: String): (Any?) -> Any? {
        val op = spec.substringBefore(' ')
        val arg = spec.substringAfter(' ', "").trim().trim('"', '\'')
        val precision = arg.toIntOrNull()?.coerceIn(0, 6) ?: 0
        val pattern = if (op == "time" || op == "date") arg.ifBlank { if (op == "time") "@time" else "@date" } else ""
        return { value ->
            when (op) {
                "default" -> if (value == null || value == JSONObject.NULL || value.toString().isEmpty()) arg else value
                "upper" -> value?.toString()?.uppercase(Locale.getDefault())
                "lower" -> value?.toString()?.lowercase(Locale.getDefault())
                "round" -> asFiniteDouble(value)?.roundToLong()
                "fixed" -> asFiniteDouble(value)?.let { String.format(Locale.getDefault(), "%.${precision}f", it) }
                "time", "date" -> asFiniteDouble(value)?.let { millis ->
                    runCatching { ZoneFormat.format(pattern, millis.toLong(), Zones.home()) }.getOrNull()
                }
                else -> value
            }
        }
    }

    fun render(template: String, state: JSONObject, variant: String): String = compile(template).render(state, variant)

    private fun lookupSegments(state: JSONObject, segments: Array<String>, indices: IntArray): Any? {
        var current: Any? = state
        for (i in segments.indices) {
            current = when (val value = current) {
                is JSONObject -> value.opt(segments[i])
                is JSONArray -> indices[i].let { idx -> if (idx >= 0) value.opt(idx) else null }
                else -> return null
            }
            if (current == null) return null
        }
        return current.takeUnless { it == JSONObject.NULL }
    }

    fun lookup(state: JSONObject, path: String): Any? {
        var current: Any? = state
        var start = 0
        val len = path.length
        while (true) {
            val dot = path.indexOf('.', start)
            val part = if (dot < 0) {
                if (start == 0) path else path.substring(start)
            } else path.substring(start, dot)
            current = when (val value = current) {
                is JSONObject -> value.opt(part)
                is JSONArray -> part.toIntOrNull()?.let(value::opt)
                else -> return null
            }
            if (current == null || dot < 0) break
            start = dot + 1
            if (start > len) break
        }
        return current.takeUnless { it == JSONObject.NULL }
    }

    fun changed(old: JSONObject?, next: JSONObject): Set<String> {
        if (old == null) return ALL_PATHS
        if (old === next) return emptySet()
        val paths = mutableSetOf<String>()
        fun visit(a: Any?, b: Any?, path: String) {
            if (a === b) return
            if (a is JSONObject && b is JSONObject) {
                val aKeys = a.keys()
                while (aKeys.hasNext()) {
                    val key = aKeys.next()
                    val av = a.opt(key)
                    val bv = b.opt(key)
                    if (av !== bv) visit(av, bv, if (path.isEmpty()) key else "$path.$key")
                }
                val bKeys = b.keys()
                while (bKeys.hasNext()) {
                    val key = bKeys.next()
                    if (!a.has(key)) visit(null, b.opt(key), if (path.isEmpty()) key else "$path.$key")
                }
            } else if (a is JSONArray && b is JSONArray && a.length() == b.length()) {
                for (i in 0 until a.length()) {
                    val ai = a.opt(i)
                    val bi = b.opt(i)
                    if (ai !== bi) visit(ai, bi, "$path.$i")
                }
            } else if (a != b) {
                paths += path
            }
        }
        visit(old, next, "")
        return paths
    }

    /** For tests and diagnostics: which named formats exist. */
    val namedFormats: Set<String> get() = Formats.names
}
