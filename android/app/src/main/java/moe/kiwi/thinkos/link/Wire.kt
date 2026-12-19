package moe.kiwi.thinkos.link

import org.json.JSONArray
import org.json.JSONObject

internal fun wireString(value: Any, minimum: Int = 0, maxBytes: Int? = null, pattern: String? = null, allowed: Set<String>? = null): String {
    require(value is String && value.codePointCount(0, value.length) >= minimum)
    require(maxBytes == null || value.toByteArray(Charsets.UTF_8).size <= maxBytes)
    require(pattern == null || Regex(pattern).matches(value))
    require(allowed == null || value in allowed)
    return value
}

internal fun wireInt(value: Any, minimum: Long, maximum: Long = Long.MAX_VALUE): Long {
    require(value is Long || value is Int || value is Short || value is Byte)
    return (value as Number).toLong().also { require(it in minimum..maximum) }
}

internal fun wireBool(value: Any): Boolean = value as? Boolean ?: throw IllegalArgumentException("Expected boolean")
internal fun wireObject(value: Any): JSONObject = value as? JSONObject ?: throw IllegalArgumentException("Expected object")
internal fun <T> wireNullable(value: Any, read: (Any) -> T): T? = if (value === JSONObject.NULL) null else read(value)
internal fun <T> wireList(value: Any, maximum: Int?, read: (Any) -> T): List<T> {
    require(value is JSONArray && (maximum == null || value.length() <= maximum))
    return List(value.length()) { read(value.get(it)) }
}
