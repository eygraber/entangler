/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.evals

import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.objects
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.useLines

/** What the JSON in [file] holds. */
internal fun parsed(file: Path): JsonElement =
    Json.parseToJsonElement(file.readText())

/** The JSON objects in [file], one to a line, and none when there is no such file. */
internal fun records(file: Path): List<JsonObject> =
    if (file.exists()) file.useLines { objects(it) } else emptyList()

/** Adds [row] to [file] as a line of its own. */
internal fun record(file: Path, row: Any) {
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
