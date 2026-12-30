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

package com.toasttab.entangler.analyzer.api

import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import java.nio.file.Path
import java.time.Duration

/** What an analyzer may ask of the worker that hosts it. */
interface Host {
    /** Facts about files the worker does not own. */
    val files: FileFacts

    /** How a checkout is built. */
    val build: Build

    /** Where the tool halves of analyzers run. */
    val tools: ToolHalves

    /** Directories and trees for what an analyzer writes. */
    val scratch: Scratch

    /** Per-file baselines cut out of repo-wide ones. */
    val baselines: Baselines

    /** Other programs, each run with a time limit. */
    val processes: Processes

    /** The limits the worker was started with. */
    val limits: Limits

    /** A memory of its own for facts another program can change, each believed for a moment and then read again. */
    fun <K : Any, V> fresh(): Memo<K, V>
}

/** Answers remembered by key. Requests for a key that is being read wait for that read. */
interface Memo<K : Any, V> {
    /** The answer for [key], which [read] gives when none is remembered. */
    fun get(key: K, read: (K) -> V): V
}

/** Facts about files the worker does not own, each read at most once while the file stays as it is. */
interface FileFacts {
    /** Names each file's path, modification time and size, and for a directory the names of its entries too. */
    fun stamp(files: List<Path?>): String

    /** Names the path, modification time and size of [file], and for a directory the names of its entries too. */
    fun stamp(file: Path?): String

    /** Whether [file] is there. */
    fun exists(file: Path): Boolean

    /** Names the files' contents, so equal files in different checkouts get the same name. */
    fun identity(files: List<Path?>): String

    /** The text of [file], or null when it cannot be read. */
    fun text(file: Path): String?

    /** What [file] holds, or null when it is no regular file or holds more than an analyzer is given. */
    fun source(file: Path): String?

    /** The result of [told] on the text of [file]. A file must always be given the same [told]. Empty when it cannot be read. */
    fun names(file: Path, told: (String) -> Set<String>): Set<String>

    /** The packages the jar or class directory at [classes] has a class of, by their dotted names. None when it cannot be read. */
    fun packages(classes: Path): Set<String>

    /** The jars directly inside [directory], sorted. */
    fun jars(directory: Path): List<Path>
}

/**
 * The jars a sync reported for an analyzer, as they are now.
 *
 * @property files where the jars are
 * @property stamp names the files as they are
 * @property missing the first that is gone, as the sync reported it, or null when all are there
 * @property partial the first the repository builds that is not a whole jar, as the sync reported it, or null when all are
 */
class Jars(
    val files: List<Path>,
    val stamp: String,
    val missing: String?,
    val partial: String?,
)

/** What a skip says of [jar], which the repository builds and which is not a whole jar now. */
fun partial(jar: String): String =
    "$jar is not a whole jar, as while its build writes it: check the file again once it is built"

/** What a sync and the checkout's build outputs say of how a checkout is built. */
interface Build {
    /** The checkout's wiring as last synced. One answer holds together: ask once for what one plan reads. */
    fun wiring(checkout: Checkout): Synced

    /** Whether a build that analyzing [relPath] depends on was not synced as the checkout is now. */
    fun outdated(checkout: Checkout, relPath: String): Boolean

    /**
     * The classpath that [sources] of [module] compile against, or null when no worktree has built a lint model that covers them.
     *
     * @param sources a source set's directory relative to the module, such as `src/testFixtures`
     */
    fun classpath(checkout: Checkout, module: String, sources: String): ModuleClasspath?

    /** The classpath [sources] of [module] compile against for [variant], another one than the usual, or null when nothing tells the two apart. */
    fun classpath(checkout: Checkout, module: String, sources: String, variant: String): ModuleClasspath?

    /**
     * Reads again what [sources] of [module] compile against, so that the next classpath asked for is as the disk is now. A
     * classpath is otherwise answered as last read, which may be from before a build began rewriting it.
     */
    fun reread(checkout: Checkout, module: String, sources: String)

    /** The classpaths [sources] of [module] compile against for the variants the checkout's commands have asked for. */
    fun asked(checkout: Checkout, module: String, sources: String): List<ModuleClasspath>

    /** The artifact at [relPath] as built in this checkout, else the most recently built copy in another worktree of its repository. */
    fun built(checkout: Checkout, relPath: String): Path?

    /**
     * A copy of [jar], which a build makes, that holds what the jar holds now and never changes, so that a tool that keeps it
     * open reads neither a jar its build is writing nor one the build has made again. Null when [jar] is not a whole jar.
     */
    fun whole(jar: Path): Path?

    /**
     * The jars a sync reported as [paths], which the build of [checkout] resolved: one Gradle fetched is where its cache holds
     * it, and one built in the repository is a copy, as [whole] gives it, of what [built] finds.
     */
    fun jars(checkout: Checkout, paths: List<String>): Jars

    /** The files of [checkout] that git says differ from its commit and exist, relative to it. Empty when git cannot say. */
    fun differing(checkout: Checkout): List<String>

    /**
     * The latest modification time among the code-generation inputs of the module at [directory]: its build scripts and the
     * files and directories under its `src` that are not Kotlin, in epoch milliseconds, or 0 when there are none.
     */
    fun generatedFrom(directory: Path): Long
}

/** A checkout's static analysis wiring as one sync left it. Files are named relative to the checkout. */
interface Synced {
    /** The first non-null result of [pick] among the synced projects whose directories hold [relPath], nearest first. */
    fun <T : Any> nearest(relPath: String, pick: (ProjectWiring) -> T?): T?

    /** The nearest synced project whose directory holds [relPath]. */
    fun owner(relPath: String): ProjectWiring?

    /** What the sections of the reader [section] share under [id], as its [SectionParser] read it. */
    fun shared(section: String, id: String): Any?
}

/**
 * What is lacking when no worktree has built the artifact at [relPath], which a sync reported for an analyzer to run with: the
 * reason to skip, which names the task that builds the artifact when a sync named it and says so when none did.
 */
fun Synced.unbuilt(code: String, relPath: String): Plan.Skip {
    val task = nearest(relPath) { project -> project.builders[relPath]?.let { it + project.elsewhere } }
    val next = task?.let { "$it builds it" } ?: "the sync named no task that builds it"
    return Plan.Skip(code, "no worktree has built $relPath ($next)", listOfNotNull(task))
}

/** Where the tool halves of analyzers run: isolated class loaders, each over one tool's jars. */
interface ToolHalves {
    /** Where the tool halves' jars are installed, with the libraries they are written against. */
    val directory: Path

    /**
     * Class loaders whose tool halves take settings of the type [settings]. A loader sees the JDK, the tool-half contract,
     * the package of [settings] and its own jars, and nothing else of the worker.
     */
    fun <S : Any> pool(settings: Class<S>): ToolPool<S>
}

/**
 * One class loader per tool classpath. The tool half is the one its jars name in `META-INF/services`, made on first use, once
 * for each [user] of a loader. The least recently used loaders beyond a limit are closed, with their tool halves, once nobody
 * is using them.
 */
interface ToolPool<S : Any> {
    /**
     * The result of [call] on the tool half of [user] in the loader for [classpath]. The loader is keyed by [name], which
     * identifies the jars as they are now, and stays open while [call] runs.
     */
    fun <T> ask(user: String, name: String, classpath: List<Path>, call: (ToolHalf<S>) -> T): T

    /** The results of [call] on each tool half a request of [user] has created, least recently used loader first. */
    fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): List<T>
}

/** Directories and trees for what an analyzer writes. */
interface Scratch {
    /** What can be made again and is kept from one worker to the next. */
    val cache: Path

    /** What is of no use to the next worker. */
    val temporary: Path

    /** An existing directory with nothing in it. */
    val empty: Path

    /** What [block] makes of a file that holds [content] at [relPath] in a tree of its own, which is deleted afterwards. */
    fun <T> copy(relPath: String, content: String, block: (Path) -> T): T

    /**
     * What [block] makes of the tree kept for [key], with [content] in it at [relPath]. Callers take turns at a tree. It outlives
     * the use: only the file under analysis is removed afterwards, and files that are already right are left alone.
     */
    fun <T> kept(key: String, relPath: String, content: String, block: (KeptTree) -> T): T

    /** Deletes the tree kept for [key], unless someone is using it. */
    fun release(key: String)

    /** Deletes the kept trees that have gone unused for the idle time. */
    fun trim()
}

/**
 * A tree kept for one classpath. It holds the file under analysis at its repo-relative path, so path globs and baselines match the
 * way they do for the real file, and beside it what a run writes or copies in.
 */
interface KeptTree {
    /** The tree's top directory. */
    val root: Path

    /** The file under analysis. */
    val file: Path

    /** Puts [text] at [relPath] under the root, unless that is what the last call left there. */
    fun write(relPath: String, text: String): Path

    /** Copies [source] to [relPath] under the root when it exists and has changed, and makes sure nothing is there when it does not. */
    fun mirror(source: Path, relPath: String): Path?

    /**
     * Deletes every file under [directory], relative to the root, but the one under analysis and [kept], which are relative to
     * the root too.
     */
    fun keep(directory: String, kept: Collection<String>)
}

/**
 * How a command ended and what it printed.
 *
 * @property exit its exit code, or [TIMED_OUT] for one that was ended
 * @property output what it wrote to its standard output
 * @property errors what it wrote to its error output, when that was asked for
 */
class Printed(
    val exit: Int,
    val output: ByteArray,
    val errors: String
)

/** The exit of a command that was ended because it took too long. */
const val TIMED_OUT = -1

/** Other programs, each run with a time limit. */
interface Processes {
    /**
     * Runs [command] in [directory] with [input] on its input and keeps what it writes to its error output. A command that has
     * not ended and closed its output within [limit] is ended along with the processes it started.
     */
    fun run(command: List<String>, directory: Path, input: ByteArray, limit: Duration): Printed

    /** What `git` prints for [arguments] in the checkout at [root], or null when it fails. */
    fun git(root: Path, arguments: List<String>): String?
}

/** The limits the worker was started with. */
interface Limits {
    /** How many compiler sessions each type-aware analyzer keeps alive, one per module classpath. */
    val sessions: Int
}
