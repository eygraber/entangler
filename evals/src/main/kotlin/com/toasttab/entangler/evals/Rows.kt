package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.PrintMessage
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.items
import com.toasttab.entangler.client.objects
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.useLines

/** The number at [key], or null when there is none. */
internal fun JsonObject.number(key: String): Double? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull

/** The strings in the array at [key], or none when there is no array. */
internal fun JsonObject.texts(key: String): List<String> =
    items(key).mapNotNull { (it as? JsonPrimitive)?.takeIf { text -> text.isString }?.contentOrNull }

/** The string at [key]. Throws when there is none. */
internal fun JsonObject.need(key: String): String =
    text(key) ?: error("no string \"$key\" among ${keys.joinToString(", ")}")

/** What the JSON in [file] holds. */
internal fun parsed(file: Path): JsonElement =
    Json.parseToJsonElement(file.readText())

/** The JSON objects in [file], one to a line, and none when there is no such file. */
internal fun records(file: Path): List<JsonObject> =
    if (file.exists()) file.useLines { objects(it) } else emptyList()

/** Adds [row] to [file] as a line of its own. */
internal fun record(file: Path, row: JsonObject) {
    Files.writeString(file, "$row\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
}

/** Those of [rows] whose session ran and took a turn. */
internal fun ran(rows: List<JsonObject>): List<JsonObject> =
    rows.filter { (it["ran"] == null || it.has("ran")) && it.has("turns") }

/** The dollars the sessions in [rows] cost, counting those with no known cost as nothing. */
internal fun spent(rows: List<JsonObject>): Double =
    rows.sumOf { it.number("cost_usd") ?: 0.0 }

/** [path] with a leading `~` replaced by [home]. */
internal fun expand(path: String, home: String): String =
    if (path == "~" || path.startsWith("~/")) home + path.drop(1) else path

/** [path] made absolute, with the links in the part of it that exists followed. */
internal fun real(path: Path): Path {
    val whole = path.toAbsolutePath().normalize()
    val existing = generateSequence(whole) { it.parent }.first { it.exists() }
    return existing.toRealPath().resolve(existing.relativize(whole))
}

/** What ends the program with [message] and status 1. */
internal fun refusal(message: String): PrintMessage =
    PrintMessage(message, statusCode = 1, printError = true)
