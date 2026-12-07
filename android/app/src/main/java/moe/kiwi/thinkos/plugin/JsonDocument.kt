package moe.kiwi.thinkos.plugin

import org.json.JSONArray
import org.json.JSONObject
import java.util.IdentityHashMap

/**
 * Persistent copy-on-write JSON document on PluginThread.
 *
 * Subtree UTF-8 byte sizes are cached by identity and updated only along the modified path.
 * Because [merge] never mutates previously snapshotted objects, [snapshot] is an O(top-level keys)
 * shallow copy that preserves reference identity (`===`) on all untouched subtrees — letting
 * main-thread [moe.kiwi.thinkos.ui.Binding.changed] skip unchanged branches in O(1).
 */
internal class JsonDocument(initial: JSONObject = JSONObject(), private val limit: Int = 256 * 1024) {
    private val sizes = IdentityHashMap<Any, Int>()
    var value: JSONObject = copy(initial) as JSONObject
        private set
    var bytes = size(value, sizes)
        private set

    fun merge(patch: JSONObject, owned: Boolean = false) {
        var pendingSizes: IdentityHashMap<Any, Int>? = null
        var shallowRetired: MutableList<Any>? = null
        var deepRetired: MutableList<Any>? = null

        fun pending(): IdentityHashMap<Any, Int> =
            pendingSizes ?: IdentityHashMap<Any, Int>(4).also { pendingSizes = it }

        fun mergeObject(target: JSONObject, source: JSONObject): Pair<JSONObject, Int> {
            var result = size(target, sizes)
            var count = target.length()
            var edits: MutableList<Pair<String, Any>>? = null
            val keys = source.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val next = source.get(key)
                val old = target.opt(key)
                if (old is JSONObject && next is JSONObject) {
                    val (mergedChild, childSize) = mergeObject(old, next)
                    if (mergedChild !== old) {
                        result += childSize - size(old, sizes)
                        (edits ?: ArrayList<Pair<String, Any>>(2).also { edits = it }) += key to mergedChild
                    }
                } else if (old != next) {
                    val detached = if (owned) next else copy(next)!!
                    val nextSize = if (detached is JSONObject || detached is JSONArray) {
                        size(detached, pending())
                    } else {
                        primitiveSize(detached)
                    }
                    val had = target.has(key)
                    result += nextSize - if (had) size(old, sizes) else 0
                    if (!had) {
                        result += stringSize(key) + 1 + if (count++ > 0) 1 else 0
                    } else if (old is JSONObject || old is JSONArray) {
                        (deepRetired ?: ArrayList<Any>(2).also { deepRetired = it }) += old
                    }
                    (edits ?: ArrayList<Pair<String, Any>>(2).also { edits = it }) += key to detached
                }
            }
            val applied = edits ?: return target to result
            val copied = shallowCopy(target)
            for (i in applied.indices) {
                val pair = applied[i]
                copied.put(pair.first, pair.second)
            }
            pending()[copied] = result
            (shallowRetired ?: ArrayList<Any>(2).also { shallowRetired = it }) += target
            return copied to result
        }

        val (nextRoot, total) = mergeObject(value, patch)
        if (total > limit) error("JSON document exceeds ${limit / 1024}KB")
        if (nextRoot !== value) {
            shallowRetired?.let { list -> for (i in list.indices) sizes.remove(list[i]) }
            deepRetired?.let { list -> for (i in list.indices) forgetNode(list[i]) }
            pendingSizes?.let { sizes.putAll(it) }
            value = nextRoot
            bytes = total
        }
    }

    /** O(top-level keys) snapshot: callers may put reserved top-level keys (`config`/`uses`/`media`) safely. */
    fun snapshot(): JSONObject = shallowCopy(value)

    fun set(key: String, next: Any?) = merge(JSONObject().put(key, next ?: JSONObject.NULL))

    private fun forgetNode(node: Any?) {
        when (node) {
            is JSONObject -> {
                sizes.remove(node)
                val keys = node.keys()
                while (keys.hasNext()) forgetNode(node.opt(keys.next()))
            }
            // Arrays are replaced atomically and never cache descendant sizes in [sizes].
            is JSONArray -> sizes.remove(node)
        }
    }

    private fun primitiveSize(node: Any?): Int = when (node) {
        null, JSONObject.NULL -> 4
        is String -> stringSize(node)
        is Boolean -> if (node) 4 else 5
        is Int -> intDigits(node.toLong())
        is Long -> intDigits(node)
        is Number -> JSONObject.numberToString(node).length
        else -> error("Unsupported JSON type")
    }

    /** Cache-free byte count for JSONArray descendants (which are never partially merged). */
    private fun rawSize(node: Any?): Int = when (node) {
        is JSONObject -> {
            var total = 2 + (node.length() - 1).coerceAtLeast(0)
            val keys = node.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                total += stringSize(key) + 1 + rawSize(node.opt(key))
            }
            total
        }
        is JSONArray -> {
            var total = 2 + (node.length() - 1).coerceAtLeast(0)
            for (i in 0 until node.length()) total += rawSize(node.opt(i))
            total
        }
        else -> primitiveSize(node)
    }

    private fun size(node: Any?, targetCache: IdentityHashMap<Any, Int>): Int {
        return when (node) {
            is JSONObject -> sizes[node] ?: targetCache[node] ?: run {
                var total = 2 + (node.length() - 1).coerceAtLeast(0)
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    total += stringSize(key) + 1 + size(node.opt(key), targetCache)
                }
                targetCache[node] = total
                total
            }
            is JSONArray -> sizes[node] ?: targetCache[node] ?: run {
                var total = 2 + (node.length() - 1).coerceAtLeast(0)
                for (i in 0 until node.length()) total += rawSize(node.opt(i))
                targetCache[node] = total
                total
            }
            else -> primitiveSize(node)
        }
    }

    companion object {
        private fun intDigits(value: Long): Int {
            if (value == 0L) return 1
            if (value == Long.MIN_VALUE) return 20
            var n = if (value < 0L) -value else value
            var digits = if (value < 0L) 1 else 0
            while (n > 0L) {
                n /= 10L
                digits++
            }
            return digits
        }

        internal fun shallowCopy(source: JSONObject): JSONObject {
            val out = JSONObject()
            val keys = source.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                out.put(key, source.opt(key))
            }
            return out
        }

        private fun stringSize(value: String): Int {
            // Count unescaped characters without allocating a quoted string and
            // byte array per list cell. Android and the JVM reference serializer
            // escape some ranges differently; let the local serializer handle
            // controls, slashes, U+2000..20FF and all surrogate code units.
            var bytes = 2
            for (i in 0 until value.length) {
                val char = value[i]
                bytes += when {
                    char in ' '..'~' && char != '"' && char != '\\' && char != '/' -> 1
                    char in '\u00a0'..'\u07ff' -> 2
                    char in '\u0800'..'\u1fff' || char in '\u2100'..'\ud7ff' || char in '\ue000'..'\uffff' -> 3
                    else -> return JSONObject.quote(value).toByteArray(Charsets.UTF_8).size
                }
            }
            return bytes
        }

        fun copy(value: Any?): Any? = when (value) {
            is JSONObject -> JSONObject().also { out ->
                val keys = value.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    out.put(k, copy(value.opt(k)))
                }
            }
            is JSONArray -> JSONArray().also { out -> for (i in 0 until value.length()) out.put(copy(value.opt(i))) }
            else -> value
        }

        fun toHost(value: Any?): Any? = when (value) {
            null, JSONObject.NULL -> null
            is JSONObject -> linkedMapOf<String, Any?>().also { out ->
                val keys = value.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    out[k] = toHost(value.opt(k))
                }
            }
            is JSONArray -> (0 until value.length()).map { toHost(value.opt(it)) }
            else -> value
        }

        fun fromHost(value: Any?): Any = when (value) {
            null -> JSONObject.NULL
            is Map<*, *> -> JSONObject().also { out -> value.forEach { (k, v) -> out.put(k as String, fromHost(v)) } }
            is List<*> -> JSONArray().also { out -> value.forEach { out.put(fromHost(it)) } }
            else -> value
        }
    }
}
