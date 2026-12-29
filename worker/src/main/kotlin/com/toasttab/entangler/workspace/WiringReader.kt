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

package com.toasttab.entangler.workspace

import com.toasttab.entangler.analyzer.api.Apart
import com.toasttab.entangler.analyzer.api.CompileWiring
import com.toasttab.entangler.analyzer.api.HostTests
import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.TreeReport
import com.toasttab.entangler.analyzer.api.VariantsApart
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.analyzer.api.strings
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant

/**
 * Reads project models, sharing equal strings and patterns between them. Not for use from two threads at once.
 *
 * @param parsers what reads the sections the analyzers' readers in the sync reported. A section none of them reads is left out
 */
internal class WiringReader(
    parsers: List<SectionParser>
) : Sharing {
    private val parsers = parsers.associateBy { it.id }
    private val strings = HashMap<String, String>()
    private val patterns = HashMap<Pair<List<String>, List<String>>, Patterns>()
    private val sets = HashMap<List<String>, Set<String>>()
    private val classpaths = HashMap<List<String>, List<String>>()
    private val same = HashMap<Any, Any>()

    /** The model of the build at [build], relative to the checkout, as [stored]. */
    fun build(build: String, stored: StoredModel): BuildModel =
        BuildModel(
            stored.follows.mapNotNull { follow -> follow.tool?.let { Follow(it, follow.version, follow.catalog, follow.key) } },
            shared(stored.shared),
            stored.projects.map { project(build, ProjectReport.of(it)) }
        )

    /** What the sections share, as [stored] holds it by the reader's id and then by its own, each read by the reader's parser. */
    fun shared(stored: Map<String, Map<String, JsonObject>>): Map<String, Map<String, Any>> =
        stored
            .mapNotNull { (section, held) ->
                val parser = parsers[section] ?: return@mapNotNull null
                section to held.mapNotNull { (id, entry) -> read { parser.shared(entry) }?.let { id to it } }.toMap()
            }
            .toMap()

    fun project(build: String, report: ProjectReport): ProjectWiring =
        ProjectWiring(
            build = build,
            path = report.path,
            dir = text(report.dir),
            script = report.script,
            scriptHash = report.scriptHash ?: NO_SCRIPT,
            sets = report.sets?.let(::texts),
            synced = Instant.ofEpochMilli(report.synced),
            included = report.included,
            compile =
            report.compile?.let {
                CompileWiring(it.models, it.libraries, it.apart?.let(::apart), it.writers, it.hostTests?.let(::hostTests))
            },
            sections = sections(report.sections),
            offers = report.offers,
            classes = report.classes,
            tasks = report.tasks.entries.associate { (task, analyzers) -> text(task) to sharedSet(analyzers) },
            umbrellas = sharedSet(report.umbrellas),
            compiles = report.compiles,
            generates = report.generates,
            builders = report.builders,
        )

    private fun sections(reported: Map<String, JsonObject>): Map<String, Any> =
        reported
            .mapNotNull { (id, section) ->
                val parser = parsers[id] ?: return@mapNotNull null
                read { parser.project(section, this) }?.let { id to it }
            }
            .toMap()

    /** Returns [parse] applied to a section, or null when its shape does not match the parser. */
    private fun <T : Any> read(parse: () -> T): T? =
        try {
            parse()
        } catch (_: SerializationException) {
            null
        }

    private fun hostTests(report: HostTestsReport): HostTests =
        HostTests(report.sources, report.main, report.libraries, report.classes, report.task)

    @Suppress("NoRawJson")
    private fun apart(source: JsonObject): VariantsApart? {
        val from = source.str("from") ?: return null
        val kinds =
            (source.keys - "from").associateWith { kind ->
                source
                    .obj(kind)
                    ?.let { variants ->
                        variants.keys
                            .mapNotNull { variant ->
                                variants.obj(variant)?.let { variant to Apart(it.strings("lacks"), it.strings("has")) }
                            }
                            .toMap()
                    }
                    .orEmpty()
            }
        return VariantsApart(from, kinds)
    }

    override fun trees(reported: List<TreeReport>): List<Tree> =
        reported.map { Tree(text(it.path), patterns(it.includes, it.excludes)) }

    override fun patterns(includes: List<String>, excludes: List<String>): Patterns =
        patterns.getOrPut(includes to excludes) { Patterns(includes, excludes) }

    override fun text(text: String): String =
        strings.getOrPut(text) { text }

    override fun texts(texts: List<String>): List<String> =
        texts.map(::text)

    override fun jars(paths: List<String>): List<String> =
        classpaths.getOrPut(paths) { texts(paths) }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> same(value: T, finish: (T) -> T): T =
        same.getOrPut(value) { finish(value) } as T

    private fun sharedSet(names: List<String>): Set<String> =
        sets.getOrPut(names.sorted()) { names.mapTo(mutableSetOf(), ::text) }
}

/** The key of a stored model, and of the directory of a sync's output, that holds what the projects' sections share. */
internal const val SHARED = "shared"

/** The key of a project's part of the model that holds its analyzers' sections, by the ids of their readers. */
internal const val SECTIONS = "sections"

/**
 * A build's model as the worker stores it. The projects are kept as the sync reported them, so that what a reader reported
 * and this worker does not read is stored all the same.
 *
 * A large build's projects repeat most of their strings, such as the jars they compile against. The text holds each repeated
 * string once, in `strings`, and where it stands a `~` and its place there. A string that begins with `~` is written with
 * another before it. A model read from text holds one instance of each repeated string.
 *
 * @property format which layout the model has. One of another layout is not read
 * @property shared what the sections share, by the reader's id and then by its own
 */
@Suppress("NoRawJson")
@Serializable
internal class StoredModel(
    val format: Int = 0,
    val follows: List<StoredFollow> = emptyList(),
    val shared: Map<String, Map<String, JsonObject>> = emptyMap(),
    val projects: List<JsonObject> = emptyList(),
) {
    fun text(): String {
        val plain = STORED.encodeToJsonElement(this).jsonObject
        val counts = LinkedHashMap<String, Int>()
        plain.eachString { counts.merge(it, 1, Int::plus) }
        val repeated = counts.filter { (text, count) -> count > 1 && text.length > REFERENCE_LENGTH }.keys.toList()
        val places = repeated.withIndex().associate { (place, text) -> text to JsonPrimitive("$REFERENCE$place") }
        val written = plain.replaced { text -> places[text] ?: JsonPrimitive(if (text.startsWith(REFERENCE)) REFERENCE + text else text) }
        return STORED.encodeToString(JsonObject(mapOf(STRINGS to JsonArray(repeated.map(::JsonPrimitive))) + written.jsonObject))
    }

    companion object {
        fun read(text: String): StoredModel? =
            try {
                val written = STORED.decodeFromString<JsonObject>(text)
                val repeated = (written[STRINGS] as? JsonArray).orEmpty().map { JsonPrimitive(it.jsonPrimitive.content) }
                val plain =
                    JsonObject(written - STRINGS).replaced { string ->
                        when {
                            string.startsWith(REFERENCE + REFERENCE) -> JsonPrimitive(string.drop(REFERENCE.length))
                            string.startsWith(REFERENCE) -> repeated[string.drop(REFERENCE.length).toInt()]
                            else -> null
                        }
                    }
                STORED.decodeFromJsonElement<StoredModel>(plain)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: IndexOutOfBoundsException) {
                null
            }
    }
}

@Serializable
internal class StoredFollow(
    val tool: String? = null,
    val version: String = "",
    val catalog: String = "",
    val key: String = "",
)

/** What a sync reported of one project, but for its analyzers' sections, which their parsers read. */
@Serializable
internal class ProjectReport @SkippedByGeneratedSerializer constructor() {
    val path: String = ""
    val dir: String = ""
    val script: String? = null
    val scriptHash: String? = null

    /** The project's source sets, or null for a project whose sync did not say. */
    val sets: List<String>? = null

    /** When it was synced, in epoch milliseconds. */
    val synced: Long = 0
    val included: List<String> = emptyList()
    val compile: CompileReport? = null
    val sections: Map<String, JsonObject> = emptyMap()
    val offers: List<List<String>> = emptyList()
    val classes: List<String> = emptyList()
    val tasks: Map<String, List<String>> = emptyMap()
    val umbrellas: List<String> = emptyList()
    val compiles: List<String> = emptyList()
    val generates: List<String> = emptyList()
    val builders: Map<String, String> = emptyMap()

    companion object {
        /** The report [project] holds. Throws a `SerializationException` when it holds none. */
        fun of(project: JsonObject): ProjectReport =
            STORED.decodeFromJsonElement<ProjectReport>(project)
    }
}

/** Where a project's compile classpath is described. */
@Serializable
internal class CompileReport @SkippedByGeneratedSerializer constructor() {
    val models: List<String> = emptyList()
    val libraries: Map<String, List<String>> = emptyMap()
    val writers: List<String> = emptyList()
    val hostTests: HostTestsReport? = null

    /** How the variants differ, which names the usual variant as `from` and each other one by its kind. */
    val apart: JsonObject? = null
}

/** The host tests of a multiplatform project's Android target, as [HostTests] says. */
@Serializable
internal class HostTestsReport @SkippedByGeneratedSerializer constructor() {
    val sources: List<String> = emptyList()
    val main: List<String> = emptyList()
    val libraries: List<String> = emptyList()
    val classes: List<String> = emptyList()
    val task: String = ""
}

/** Calls [each] with every string value under this element, in the order the text has them. */
@Suppress("NoRawJson")
private fun JsonElement.eachString(each: (String) -> Unit) {
    when (this) {
        is JsonObject -> values.forEach { it.eachString(each) }

        is JsonArray -> forEach { it.eachString(each) }

        is JsonPrimitive -> {
            if (isString) {
                each(content)
            }
        }
    }
}

/** This element with each string value replaced when [other] returns a replacement. */
@Suppress("NoRawJson")
private fun JsonElement.replaced(other: (String) -> JsonPrimitive?): JsonElement =
    when (this) {
        is JsonObject -> JsonObject(mapValues { (_, value) -> value.replaced(other) })
        is JsonArray -> JsonArray(map { it.replaced(other) })
        is JsonPrimitive -> if (isString) other(content) ?: this else this
    }

/** The key of a stored model's text that holds the strings the model repeats. */
private const val STRINGS = "strings"

private const val REFERENCE = "~"

/** Strings no longer than this are stored inline because a reference would take as much space. */
private const val REFERENCE_LENGTH = 6

private val STORED =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        encodeDefaults = true
    }
