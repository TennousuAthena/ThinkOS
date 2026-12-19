package moe.kiwi.thinkos.i18n

import org.json.JSONObject
import java.io.File
import java.text.NumberFormat
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * A plugin's translated strings: `i18n/<table>.json`, flat `{"key": "text"}`.
 *
 *  - lookup falls back through [LocaleChain] to English, so a missing translation never leaves a hole
 *  - `{name}` placeholders are replaced; numbers are formatted for the locale (digits, separators)
 *  - plural forms are `key.one`, `key.few`, … with `key.other` as the required fallback
 */
class StringTable private constructor(
    initial: Map<String, Map<String, String>>,
    private val sources: Map<String, File>,
) {
    constructor(tables: Map<String, Map<String, String>>) : this(tables, emptyMap())

    private val cache = ConcurrentHashMap<String, Map<String, String>>(initial)

    val languages: Set<String>
        get() {
            if (sources.isEmpty()) return cache.keys
            val valid = LinkedHashSet<String>()
            for (name in sources.keys) {
                if (tableFor(name) != null) valid.add(name)
            }
            for ((name, table) in cache) {
                if (table !== INVALID) valid.add(name)
            }
            return valid
        }

    internal fun loadedFileCount(): Int = cache.values.count { it !== INVALID }

    private fun tableFor(name: String): Map<String, String>? {
        cache[name]?.let { return if (it === INVALID) null else it }
        val file = sources[name] ?: return null
        val parsed = try {
            if (file.length() > MAX_FILE_BYTES) null else parse(file.readText())
        } catch (_: Exception) {
            null
        }
        val stored = parsed ?: INVALID
        val existing = cache.putIfAbsent(name, stored) ?: stored
        return if (existing === INVALID) null else existing
    }

    // NumberFormat is expensive on API 27 and is not thread-safe. Keep one per calling
    // thread and replace it when the locale changes; string-only arguments need none.
    private val numberFormat = ThreadLocal<Pair<Locale, NumberFormat>>()
    private fun numbers(locale: Locale): NumberFormat {
        numberFormat.get()?.let { if (it.first == locale) return it.second }
        return NumberFormat.getInstance(locale).apply {
            maximumFractionDigits = 3
            numberFormat.set(locale to this)
        }
    }

    fun raw(key: String, locale: Locale): String? {
        for (name in LocaleChain.candidates(locale)) tableFor(name)?.get(key)?.let { return it }
        return null
    }

    fun has(key: String): Boolean {
        val plural = "$key.other"
        for ((_, table) in cache) {
            if (table !== INVALID && (key in table || plural in table)) return true
        }
        for (name in sources.keys) {
            if (cache.containsKey(name)) continue
            val table = tableFor(name) ?: continue
            if (key in table || plural in table) return true
        }
        return false
    }

    /** Null when no table has the key, so callers can decide what a missing string looks like. */
    fun format(key: String, locale: Locale, params: Map<String, Any?> = emptyMap()): String? {
        val count = (params["count"] as? Number)?.toDouble()
        val template = (if (count != null) raw("$key.${Plurals.category(locale, count)}", locale) ?: raw("$key.other", locale) else null)
            ?: raw(key, locale) ?: return null
        if (params.isEmpty() || '{' !in template) return template
        return buildString {
            var i = 0
            while (i < template.length) {
                val open = template.indexOf('{', i)
                val close = if (open >= 0) template.indexOf('}', open) else -1
                if (open < 0 || close < 0) { append(template, i, template.length); break }
                append(template, i, open)
                val name = template.substring(open + 1, close)
                when (val value = if (name in params) params[name] else null) {
                    null -> append(template, open, close + 1)         // unknown placeholder stays visible
                    is Number -> append(numbers(locale).format(value))
                    else -> append(value.toString())
                }
                i = close + 1
            }
        }
    }

    companion object {
        const val MAX_FILE_BYTES = 64 * 1024
        const val MAX_KEYS = 512
        private val INVALID: Map<String, String> = Collections.unmodifiableMap(HashMap(0))
        val EMPTY = StringTable(emptyMap())

        /** Indexes `i18n/` tables in [pluginDirectory] and parses each language lazily on demand; damaged files are skipped. */
        fun load(pluginDirectory: File): StringTable {
            val files = File(pluginDirectory, "i18n").listFiles { f -> f.isFile && f.extension == "json" } ?: return EMPTY
            val sources = linkedMapOf<String, File>()
            for (file in files.sortedBy { it.name }.take(32)) {
                if (file.length() > MAX_FILE_BYTES) continue
                sources[file.nameWithoutExtension] = file
            }
            return if (sources.isEmpty()) EMPTY else StringTable(emptyMap(), sources)
        }

        fun parse(text: String): Map<String, String>? = try {
            val json = JSONObject(text)
            if (json.length() > MAX_KEYS) null
            else json.keys().asSequence().associateWith { json.get(it) as? String ?: return null }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Turns `"@key"` into text. `@@literal` is an escaped literal `@literal`. For the system scope the
 * key `a.b.c` names the Android string resource `a_b_c`; for a plugin it is a key of its own table.
 */
class Labels(
    private val system: (String) -> String?,
    private val localizedSystem: ((String, Locale) -> String?)?,
    private val plugin: (pluginId: String, key: String, locale: Locale, params: Map<String, Any?>) -> String?,
) {
    constructor(system: (String) -> String?, plugin: (String, String, Locale, Map<String, Any?>) -> String?) : this(system, null, plugin)
    fun resolve(scope: String, text: String, locale: Locale = Locale.getDefault(), params: Map<String, Any?> = emptyMap()): String = when {
        text.startsWith("@@") -> text.substring(1)
        text.startsWith("@") -> {
            val key = text.substring(1)
            (if (scope == "system") localizedSystem?.invoke(key, locale) ?: system(key) else plugin(scope, key, locale, params)) ?: key
        }
        else -> text
    }

    companion object {
        fun isReference(text: String) = text.startsWith("@") && !text.startsWith("@@")
    }
}
