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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.items
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.run
import com.toasttab.entangler.client.text
import com.toasttab.entangler.log.LoggedEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readLines

/** What one analyzer said of a check: its [outcome] and findings, and the milliseconds from request to result and inside the analyzer. */
internal data class Analysis(
    val analyzer: String,
    val outcome: String,
    val cached: Boolean,
    val total: Double,
    val inside: Double,
    val found: List<JsonElement>,
    val note: String?,
)

/** An analyzer's outcome with what it found, which is what two checks of the same content have to agree on. */
internal data class Verdict(
    val outcome: String,
    val found: List<JsonElement>,
)

/** Heap in use, heap committed and metaspace, in MB. */
internal data class Memory(
    val used: Int,
    val committed: Int,
    val metaspace: Int,
)

/** A process that answers each line it is sent with one line. */
internal interface Exchange : AutoCloseable {
    /** Sends [line] and returns the line that answers it. */
    fun exchange(line: String): String
}

/**
 * The running worker of an [installation] as the benchmarks use it. Checks send content over its socket, so no file is
 * written. Everything outside this process is reached through what it is given: [time] is read and waited for, [ask] sends
 * a request over the worker's socket, [start] starts the worker when it is not running, [requireTelling] does that and ends
 * the program unless the worker tells agents what it finds, [eventsOf] gives the events the worker logged for a session,
 * [runner] runs a command in a directory with its input, [http] posts a body to a URL and [connect] starts a process to
 * exchange lines with.
 */
internal class Client(
    val installation: Installation,
    val time: Time,
    private val ask: (String) -> String,
    val start: () -> Unit,
    val requireTelling: () -> Unit,
    val eventsOf: (String) -> List<LoggedEvent>,
    private val runner: (List<String>, Path?, String) -> Ran,
    private val http: (URI, String) -> Unit,
    val connect: (List<String>) -> Exchange,
) {
    /** The to-do app's Kotlin files, one a line. A run on another project names its own list. */
    val files: Path = installation.home.resolve("bench/todo-files.txt")

    /** Where the worker takes Claude Code's HTTP hooks. */
    val hookUrl: URI by lazy { URI("http://127.0.0.1:${installation.port}/hook/claude") }

    /** What the worker says of itself. */
    fun status(): String =
        ask("CMD status\n")

    /** Runs [command] in [directory], by default this process's own, with [input] as all it can read. */
    fun run(command: List<String>, directory: Path? = null, input: String = ""): Ran =
        runner(command, directory, input)

    /** The files that the list [named] holds, by default the to-do app's, one a line relative to the [worktree], as paths. */
    fun sources(named: Path?, worktree: Path): List<Path> =
        listed(named ?: files, worktree)

    /** Analyzes [content] as the file at [path] and returns what each analyzer said. */
    fun check(path: Path, content: String): List<Analysis> =
        analysesOf(ask("CHECK ${content.toByteArray().size} $path\n$content"))

    /** The analyzers the build wires for the file at [path], in the order tables list them. */
    fun analyzers(path: Path, content: String): List<String> {
        val wired = check(path, content).map { it.analyzer }
        return ANALYZERS.filter { it in wired }
    }

    /** Waits until the worker has no job under way, which is when its own warm-up is over. */
    fun settle() {
        while (IDLE !in status()) {
            time.pause(SETTLE_POLL)
        }
    }

    /** The worker's process id. */
    fun pid(): String =
        pidOf(status()) ?: error("the worker's status names no process")

    /** The directory of the JDK tools beside the java that runs the worker. */
    fun jdkTools(): Path =
        Path.of(run(listOf("ps", "-o", "comm=", "-p", pid())).output.trim()).parent

    /** The worker's resident memory in MB. */
    fun resident(): Int =
        (run(listOf("ps", "-o", "rss=", "-p", pid())).output.trim().toIntOrNull() ?: 0) / KB_PER_MB

    /** Sends [event] to the worker as Claude Code's HTTP hooks do and returns the milliseconds the reply took. */
    fun post(event: JsonObject): Double =
        time.timed { http(hookUrl, event.toString()) }.first
}

/** The client of the worker of an [installation]. */
internal fun clientOf(installation: Installation): Client {
    val worker = Worker(installation)
    val runner = { command: List<String>, directory: Path?, input: String -> run(command, directory, input = input) }
    return Client(installation, SystemTime, worker::ask, worker::start, worker::requireTelling, worker::eventsOf, runner, ::post, ::Served)
}

/** What each analyzer said in the worker's [reply] to a check. */
internal fun analysesOf(reply: String): List<Analysis> =
    Json.parseToJsonElement(reply).jsonObject.items("analyses").filterIsInstance<JsonObject>().map { analysis ->
        Analysis(
            analyzer = analysis.text("analyzer").orEmpty(),
            outcome = analysis.text("outcome").orEmpty(),
            cached = analysis.has("cached"),
            total = (analysis.number("totalMicros") ?: 0.0) / MICROS_PER_MILLI,
            inside = (analysis.number("runMicros") ?: 0.0) / MICROS_PER_MILLI,
            found = analysis.items("found"),
            note = analysis.text("note"),
        )
    }

/** Each analyzer's verdict. */
internal fun List<Analysis>.verdicts(): Map<String, Verdict> =
    associate { it.analyzer to Verdict(it.outcome, it.found) }

/** The option that names a list of files to check in place of the to-do app's. */
internal fun CliktCommand.filesOption() =
    option("--files", help = "A list of files, one a line relative to the worktree, by default the to-do app's").path()

/** The files a [listing] names, one a line relative to the [worktree], as paths. */
internal fun listed(listing: Path, worktree: Path): List<Path> =
    listing.readLines().map { it.trim() }.filter { it.isNotEmpty() }.map { worktree.resolve(it) }

/** The process id a worker's [status] begins with, or null when it names none. */
internal fun pidOf(status: String): String? =
    PID.matchAt(status, 0)?.groupValues?.get(1)

/** The heap and metaspace a worker's [status] reports, all 0 when it reports none. */
internal fun memoryOf(status: String): Memory =
    MEMORY.find(status)?.destructured?.let { (used, committed, metaspace) -> Memory(used.toInt(), committed.toInt(), metaspace.toInt()) }
        ?: Memory(0, 0, 0)

/** The garbage collection time a worker's [status] reports over all its collectors, in ms. */
internal fun collectionMillisOf(status: String): Long =
    COLLECTIONS.findAll(status).sumOf { it.groupValues[1].toLong() }

/** The analyzers in the order tables list them. */
internal val ANALYZERS = listOf("spotless", "buf", "detekt", "detekt-tr", "lint")

private val PID = Regex("pid (\\d+)")
private val MEMORY = Regex("heap (\\d+) MB used of (\\d+) MB committed, metaspace (\\d+) MB")
private val COLLECTIONS = Regex("collections (\\d+) ms")
private val SETTLE_POLL = Duration.ofMillis(500)
private const val IDLE = " 0 jobs under way"
