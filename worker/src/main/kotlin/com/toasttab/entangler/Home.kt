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

package com.toasttab.entangler

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * Where a worker keeps what it writes, each kind in a directory of its own. The launcher decides them and names them to the
 * worker it starts.
 *
 * @property logs the logs and the stats
 * @property cache what can be made again: synced models, the analyzers' caches, the last answer about a newer version and scratch files
 * @property run the socket and the lock, in a directory only the person can read
 * @property config the mode, once someone sets it
 */
internal class Directories(
    val logs: Path,
    val cache: Path,
    val run: Path,
    val config: Path
)

/**
 * An installation and where its worker keeps its state. Nothing is written under [root].
 *
 * An installation is a distribution, with the worker's jars in `lib` beside the launcher's directory, or a source checkout, which
 * builds that distribution into `build/install/worker`.
 *
 * @property port the port the worker listens on for HTTP, which tells the installations of one machine apart
 */
internal class Home(
    val root: Path,
    val port: Int,
    directories: Directories
) {
    /** Whether the installation is a source checkout, which is built where it is and updated with git. */
    val source: Boolean = !root.resolve(WORKER_JAR).exists()
    private val distribution: Path = if (source) root.resolve("build/install/worker") else root
    val run: Path = directories.run
    val socket: Path = run.resolve("worker.sock")
    val lock: Path = run.resolve("worker.lock")

    /** Where the launcher reads which variables each harness gives the hooks it runs. */
    val given: Path = run.resolve("given")
    val mode: Path = directories.config.resolve("mode")
    val logs: Path = directories.logs
    val update: Path = directories.cache.resolve("update.json")
    val cache: Path = directories.cache
    val scratch: Path = directories.cache.resolve("tmp")
    val sync: Path = directories.cache.resolve("sync")
    val syncScript: Path = distribution.resolve("sync/model.init.gradle")
    val syncLogic: Path = distribution.resolve("sync")

    /** Where the jars of analyzers and harnesses that are not part of the installation go. */
    val extensions: Path = root.resolve("extensions")
    val tools: Path = distribution.resolve("tools")
    val launcher: Path = root.resolve("bin/entangle")

    /**
     * The jars in [extensions] as they were when this was made, in the order of their names: the ones the launcher put on the
     * classpath of a worker it started then.
     */
    val extensionJars: List<Path> =
        runCatching { extensions.listDirectoryEntries().filter { JAR_ENDINGS.any(it.name::endsWith) }.sorted() }.getOrDefault(emptyList())

    /** The jars a sync loads into the build it reads: the sync's own, the analyzers' readers and the extensions. */
    fun syncJars(): List<Path> =
        jarsIn(syncLogic) + extensionJars
}

/** The endings the JVM takes a file in a classpath wildcard by. */
private val JAR_ENDINGS = listOf(".jar", ".JAR")

private fun jarsIn(directory: Path): List<Path> =
    runCatching { directory.listDirectoryEntries("*.jar").sorted() }.getOrDefault(emptyList())

/**
 * The installation at [root] with the port and the directories the launcher named in [environment], or null when it names
 * them not, as when the worker is started by anything else.
 */
internal fun homeOf(root: Path, environment: Map<String, String>): Home? {
    val named = DIRECTORIES.map { environment[it]?.takeIf(String::isNotEmpty)?.let(Path::of) ?: return null }
    val port = environment[PORT]?.toIntOrNull() ?: return null
    return Home(root, port, Directories(named[0], named[1], named[2], named[3]))
}

private const val WORKER_JAR = "lib/worker.jar"
private const val PORT = "ENTANGLER_PORT"
private val DIRECTORIES = listOf("ENTANGLER_LOGS", "ENTANGLER_CACHE", "ENTANGLER_RUNTIME", "ENTANGLER_CONFIG")
