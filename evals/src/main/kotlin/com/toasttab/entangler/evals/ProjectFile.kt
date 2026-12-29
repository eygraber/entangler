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

import com.toasttab.entangler.client.refusal
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * What a project file says.
 *
 * @property variable where results, transcripts and logs go, by default `var` beside the file
 * @property tasks the file that holds the tasks
 * @property closing the text added to every prompt
 * @property checks the Gradle task that makes each check, with `{module}` where a task's module goes
 * @property callersCompile the Gradle task that compiles a module that calls what a task changed
 * @property goal whether a Codex session is given its prompt as a goal
 * @property sessionCap the dollars one Claude Code session may spend
 * @property cap the dollars recorded in the results file after which no session starts
 * @property timeout the seconds a session may run
 * @property withheld the environment variables no session is given
 * @property flags patterns in a session's shell commands worth a note while it runs
 */
@Serializable
internal data class ProjectSettings(
    val base: String,
    @SerialName("var") val variable: String = "var",
    val tasks: String,
    val closing: String,
    val streams: List<Stream> = emptyList(),
    val checks: Map<String, String> = emptyMap(),
    @SerialName("callers_compile") val callersCompile: String? = null,
    @SerialName("dependency_cache") val dependencyCache: String? = null,
    val goal: Boolean = true,
    @Suppress("NoRawJson")
    @SerialName("session_cap") val sessionCap: JsonPrimitive? = null,
    val cap: Double? = null,
    val timeout: Double? = null,
    val repeats: Double? = null,
    @SerialName("withheld_environment") val withheld: List<String> = emptyList(),
    @SerialName("codex_full_access") val codexFullAccess: Boolean = true,
    val flags: List<Flag> = emptyList(),
    @SerialName("main_checkout") val mainCheckout: String? = null,
)

/** A checkout with the harness and model whose sessions run in it. */
@Serializable
internal data class Stream(
    val name: String,
    val worktree: String? = null,
    val harness: String? = null,
    val model: String? = null,
    val command: String? = null,
    val home: String? = null,
    @SerialName("gradle_home") val gradleHome: String? = null,
)

/** A [pattern] in a session's shell commands and the [note] it is worth. */
@Serializable
internal data class Flag(
    val pattern: String,
    val note: String,
)

/**
 * A task: its prompt, the modules its checks run in and those that must still compile, the paths whose tests are counted,
 * and the form its change must have, each pair a path and a pattern.
 */
@Serializable
internal data class Task(
    val id: String,
    val level: String? = null,
    @Suppress("NoRawJson")
    val kind: JsonElement = JsonNull,
    val prompt: String? = null,
    val modules: List<String> = emptyList(),
    val compile: List<String> = emptyList(),
    val tests: List<String> = emptyList(),
    @SerialName("must_match") val mustMatch: List<List<String>> = emptyList(),
    @SerialName("must_not_match") val mustNotMatch: List<List<String>> = emptyList(),
    @SerialName("must_be_gone") val mustBeGone: List<String> = emptyList(),
)

/** A project file, [file], with its paths made absolute against its directory and `~` meaning [home]. */
internal class ProjectFile(
    val file: Path,
    private val home: String
) {
    private val directory = file.toAbsolutePath().parent
    val settings: ProjectSettings = decoded(file)
    val base: String = settings.base

    /** Where results, transcripts and logs go. */
    val variable: Path = path(settings.variable)
    val results: Path = variable.resolve("results.jsonl")
    val grades: Path = variable.resolve("grades.jsonl")
    val quality: Path = variable.resolve(QUALITY)
    val runs: Path = variable.resolve("runs")
    val tasks: List<Task> = decoded(path(settings.tasks))

    /** The text added to every prompt. */
    val closing: String = "\n\n" + settings.closing

    /** The streams by name, in the file's order. */
    val streams: Map<String, Stream> = settings.streams.associateBy { it.name }

    /** [value] as a real path, taken from the project file's directory when it is relative. */
    fun path(value: String): Path =
        real(directory.resolve(expand(value, home)))

    /** The real path of the checkout of [stream]. */
    fun worktree(stream: Stream): Path =
        real(Path.of(expand(stream.worktree.needed("worktree"), home)))

    /** The stream named [name]. Ends the program when there is none. */
    fun stream(name: String): Stream =
        streams[name] ?: throw refusal("$file has no stream named $name")

    /** The Gradle user homes of the streams that have one. */
    fun gradleHomes(): List<Path> =
        streams.values.mapNotNull { it.gradleHome }.map { path(it) }

    /** The environment that points Gradle at the own user home of [stream], when it has one. */
    fun gradle(stream: Stream): Map<String, String> =
        stream.gradleHome
            ?.let {
                mapOf(
                    "GRADLE_USER_HOME" to path(it).toString(),
                    "GRADLE_RO_DEP_CACHE" to path(settings.dependencyCache.needed("dependency_cache")).toString()
                )
            }
            .orEmpty()

    /** The Gradle tasks that grade a change for [task], by the name of the check they make. */
    fun checks(task: Task): List<Pair<String, List<String>>> {
        val named = settings.checks.map { (name, form) -> name to task.modules.map { module(form, it) } }
        val callers = settings.callersCompile?.takeIf { it.isNotEmpty() } ?: return named
        return named + ("callers_compile" to task.compile.map { module(callers, it) })
    }

    /** The harness the sessions of [stream] run in. */
    fun harness(stream: Stream): Harness =
        Harness(stream.harness.needed("harness"), stream.command, settings.goal, settings.sessionCap?.content ?: DEFAULT_SESSION_CAP)
}

private inline fun <reified T> decoded(file: Path): T =
    try {
        PROJECT.decodeFromString<T>(file.readText())
    } catch (wrong: SerializationException) {
        throw refusal("$file: ${wrong.message}").apply { initCause(wrong) }
    }

private fun module(form: String, module: String): String =
    form.replace("{module}", module)

private val PROJECT =
    Json {
        ignoreUnknownKeys = true
    }
private const val DEFAULT_SESSION_CAP = "40"
