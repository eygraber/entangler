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
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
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
            compile = report.compile?.let { CompileWiring(it.models, it.libraries, it.apart?.let(::apart)) },
            sections = sections(report.sections),
            offers = report.offers,
            classes = report.classes,
            tasks = report.tasks.entries.associate { (task, analyzers) -> text(task) to sharedSet(analyzers) },
            umbrellas = sharedSet(report.umbrellas),
            compiles = report.compiles,
        )

    private fun sections(reported: Map<String, JsonObject>): Map<String, Any> =
        reported
            .mapNotNull { (id, section) ->
                val parser = parsers[id] ?: return@mapNotNull null
                read { parser.project(section, this) }?.let { id to it }
            }
            .toMap()

    /** What [parse] makes of a section, or null for a section of another shape than its parser reads. */
    private fun <T : Any> read(parse: () -> T): T? =
        try {
            parse()
        } catch (_: SerializationException) {
            null
        }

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
 * @property format which layout the model has. One of another layout is not read
 * @property shared what the sections share, by the reader's id and then by its own
 */
@Serializable
internal class StoredModel(
    val format: Int = 0,
    val follows: List<StoredFollow> = emptyList(),
    val shared: Map<String, Map<String, JsonObject>> = emptyMap(),
    val projects: List<JsonObject> = emptyList(),
) {
    /** The model as the text of its file. */
    fun text(): String =
        STORED.encodeToString(this)

    companion object {
        /** The model [text] holds, or null when it holds none. */
        fun read(text: String): StoredModel? =
            try {
                STORED.decodeFromString<StoredModel>(text)
            } catch (_: SerializationException) {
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

/**
 * What a sync reported of one project, but for its analyzers' sections, which their parsers read.
 *
 * @property sets the project's source sets, or null for a project whose sync did not say
 * @property synced when it was synced, in epoch milliseconds
 */
@Serializable
internal class ProjectReport(
    val path: String = "",
    val dir: String = "",
    val script: String? = null,
    val scriptHash: String? = null,
    val sets: List<String>? = null,
    val synced: Long = 0,
    val included: List<String> = emptyList(),
    val compile: CompileReport? = null,
    val sections: Map<String, JsonObject> = emptyMap(),
    val offers: List<List<String>> = emptyList(),
    val classes: List<String> = emptyList(),
    val tasks: Map<String, List<String>> = emptyMap(),
    val umbrellas: List<String> = emptyList(),
    val compiles: List<String> = emptyList(),
) {
    companion object {
        /** The report [project] holds. Throws a `SerializationException` when it holds none. */
        fun of(project: JsonObject): ProjectReport =
            STORED.decodeFromJsonElement<ProjectReport>(project)
    }
}

/**
 * Where a project's compile classpath is described.
 *
 * @property apart how the variants differ, which names the usual variant as `from` and each other one by its kind
 */
@Serializable
internal class CompileReport(
    val models: List<String> = emptyList(),
    val libraries: Map<String, List<String>> = emptyMap(),
    val apart: JsonObject? = null,
)

private val STORED =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        encodeDefaults = true
    }
