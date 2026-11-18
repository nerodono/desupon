package moe.desupon.config

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val configJson = Json { explicitNulls = false; encodeDefaults = true }

/** Resolver policy of the persisted node representation, before conversion to Mihomo. */
@Serializable
internal data class DomainResolverDto(val server: String, val strategy: String)

internal fun jsonObject(vararg values: Pair<String, Any?>): JsonObject = JsonObject(
    values.mapNotNull { (key, value) -> value?.let { key to jsonValue(it) } }.toMap(LinkedHashMap()),
)

internal fun jsonValue(value: Any): JsonElement = when (value) {
    is JsonElement -> value
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    is Iterable<*> -> JsonArray(value.filterNotNull().map(::jsonValue))
    else -> error("unsupported JSON value")
}
