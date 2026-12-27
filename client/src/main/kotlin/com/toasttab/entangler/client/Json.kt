package com.toasttab.entangler.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** The JSON objects among [lines], which hold one each, passing over every line that holds anything else. */
fun objects(lines: Sequence<String>): List<JsonObject> =
    lines.mapNotNull { runCatching { Json.parseToJsonElement(it) }.getOrNull() as? JsonObject }.toList()

/** The id of the session a harness printed [events] for: the first id one of them names. */
fun sessionOf(events: List<JsonObject>): String? =
    events.firstNotNullOfOrNull { event -> SESSION_KEYS.firstNotNullOfOrNull { key -> event.text(key)?.takeIf { it.isNotEmpty() } } }

/** The string at [key], or null when there is none. */
fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** The object at [key], or an empty one when there is none. */
fun JsonObject.child(key: String): JsonObject =
    this[key] as? JsonObject ?: JsonObject(emptyMap())

/** The elements of the array at [key], or none when there is no array. */
fun JsonObject.items(key: String): List<JsonElement> =
    this[key] as? JsonArray ?: emptyList()

/** Whether the value at [key] is present and is not null, false, zero or empty. */
fun JsonObject.has(key: String): Boolean =
    when (val value = this[key]) {
        null, JsonNull -> false
        is JsonObject -> value.isNotEmpty()
        is JsonArray -> value.isNotEmpty()
        is JsonPrimitive -> if (value.isString) value.content.isNotEmpty() else value.booleanOrNull ?: (value.doubleOrNull != 0.0)
    }

private val SESSION_KEYS = listOf("session_id", "thread_id")
