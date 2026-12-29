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

import com.github.benmanes.caffeine.cache.Scheduler
import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Kept
import com.toasttab.entangler.UNUSED
import com.toasttab.entangler.Watch
import com.toasttab.entangler.Watching
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.monotonic
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * A repository, named by its main checkout.
 *
 * @param watching tells when git's bookkeeping of the repository's worktrees changes
 */
internal class Repo(
    val main: Path,
    watching: Watching
) {
    private val bookkeeping = main.resolve(".git/worktrees")

    @Suppress("PropertyUsedBeforeDeclaration")
    private val watch: Watch =
        watching.watch({ false }) { entry ->
            if (entry == null || entry == bookkeeping || entry.parent == bookkeeping || entry.name == LOCATION) {
                listed.changed(main)
            }
        }
    private val listed: Kept<Path, List<Path>> = Kept(UNUSED, ::monotonic, Scheduler.disabledScheduler(), { _, _ -> list() }) { watch.close() }

    /**
     * The main checkout and its linked worktrees, read from git's own bookkeeping when that has changed since they were last
     * read. A build output one of them lacks can come from another.
     */
    fun checkouts(): List<Path> =
        listed.get(main)

    @Suppress("PropertyUsedBeforeDeclaration")
    private fun list(): List<Path> {
        val entries = bookkeeping.takeIf { it.isDirectory() }?.listDirectoryEntries().orEmpty()
        if (!watch.cover(listOf(main.resolve(".git"), bookkeeping) + entries, emptyList())) {
            listed.changed(main)
        }
        return listOf(main) +
            entries.mapNotNull { entry ->
                entry
                    .resolve(LOCATION)
                    .takeIf { it.isRegularFile() }
                    ?.readText()
                    ?.trim()
                    ?.let { entry.resolve(it).normalize().parent }
                    ?.takeIf { it.isDirectory() }
            }
    }
}

internal class Worktree(
    override val root: Path,
    val repo: Repo
) : Checkout {
    private val modules = Fresh<String, String>(FRESH)

    /** This worktree first, then the repository's others. */
    fun buildRoots(): List<Path> =
        listOf(root) + repo.checkouts().filter { it != root }

    /** The closest directory above [relPath] that has a build script, relative to the root, or null when only the root has one. */
    fun moduleOf(relPath: String): String? =
        modules
            .get(relPath.substringBeforeLast('/', "")) { start ->
                var directory = start
                while (directory.isNotEmpty() && BUILD_SCRIPTS.none { root.resolve("$directory/$it").exists() }) {
                    directory = directory.substringBeforeLast('/', "")
                }
                directory
            }
            .ifEmpty { null }
}

/**
 * Maps a file to the worktree that contains it: the closest git checkout above it, when that has a Gradle wrapper at its root.
 * Files anywhere else are never read, and neither is a link or what lies behind a linked directory that leads out of the
 * checkout. A checkout is known by its real path, so one reached through a link is the same worktree.
 *
 * @param watching what each repository found is given to follow its worktrees with
 */
internal class Worktrees(
    private val watching: Watching
) {
    private val repos = ConcurrentHashMap<Path, Repo>()
    private val byRoot = ConcurrentHashMap<Path, Worktree>()
    private val roots = Fresh<Path, Pair<Path, String>?>(FRESH)

    /** The repositories that held something asked about since the worker started. */
    fun repos(): List<Repo> =
        repos.values.sortedBy { it.main }

    fun find(file: Path): Pair<Worktree, String>? {
        val absolute = file.toAbsolutePath().normalize()
        if (absolute.isSymbolicLink()) {
            return null
        }
        val (root, within) = roots.get(absolute.parent ?: return null, ::checkout) ?: return null
        val relPath = if (within.isEmpty()) absolute.name else "$within/${absolute.name}"
        if ("/build/" in "/$relPath") {
            return null
        }
        return worktree(root) to relPath
    }

    /** The worktree that holds [directory], which need not exist. */
    fun at(directory: Path): Worktree? =
        roots.get(directory.toAbsolutePath().normalize(), ::checkout)?.let { worktree(it.first) }

    /**
     * The worktrees a shell command run in [directory] concerns: those it names by a path inside them, or else the ones it changes
     * into, or else the one it runs in. A command that changes into a directory outside every worktree, or into one only the
     * shell can resolve, concerns none.
     */
    fun concerned(command: String, directory: Path?): List<Worktree> {
        val expanded = expand(command)
        val named = PATHS.findAll(expanded).mapNotNull { path -> runCatching { at(Path.of(path.value)) }.getOrNull() }.distinct().toList()
        if (named.isNotEmpty() || directory == null) {
            return named
        }
        return visits(expanded, directory).orEmpty().mapNotNull { runCatching { at(it) }.getOrNull() }.distinct()
    }

    /**
     * The worktree every part of a shell command run in [directory] runs in, or null when it runs in more than one, outside
     * every worktree, or somewhere only the shell can resolve.
     */
    fun ranIn(command: String, directory: Path): Worktree? =
        visits(expand(command), directory)?.map { runCatching { at(it) }.getOrNull() }?.distinct()?.singleOrNull()

    /**
     * The directories a shell command run in [directory] is in at some point: the ones it changes into, each from the one before,
     * or [directory] when it changes into none. Null when one of them is only the shell's to resolve.
     */
    private fun visits(command: String, directory: Path): List<Path>? {
        val visited = mutableListOf<Path>()
        for (change in CHANGE.findAll(command)) {
            val into = change.groupValues[2].trim('"', '\'')
            if (change.groupValues[1] != "cd" || SHELL_ONLY.containsMatchIn(into)) {
                return null
            }
            visited.add((visited.lastOrNull() ?: directory).resolve(into).normalize())
        }
        return visited.ifEmpty { listOf(directory) }
    }

    private fun expand(command: String): String =
        command.replace("~/", "$USER_HOME/").replace("\$HOME/", "$USER_HOME/")

    /**
     * The closest git checkout at or above [start] when it has a Gradle wrapper, by its real path, and where [start] really is
     * inside it. Null when there is none, or when a link on the way leads out of it.
     */
    private fun checkout(start: Path): Pair<Path, String>? {
        var directory: Path? = start
        while (directory != null && !directory.resolve(".git").exists()) {
            directory = directory.parent
        }
        val root = directory?.takeIf { it.resolve(WRAPPER).exists() } ?: return null
        val real = root.toRealPath()
        val inside = if (start.exists()) start.toRealPath() else real.resolve(root.relativize(start))
        return (real to real.relativize(inside).toString()).takeIf { inside.startsWith(real) }
    }

    private fun worktree(root: Path): Worktree =
        byRoot.computeIfAbsent(root) { _ ->
            val main = gitDirectory(root)?.toString()?.takeIf { LINKED in it }?.let { Path.of(it.substringBefore(LINKED)) }
            Worktree(root, repos.computeIfAbsent(main?.let { runCatching { it.toRealPath() }.getOrDefault(it) } ?: root) { Repo(it, watching) })
        }
}

private val USER_HOME: String = System.getProperty("user.home")
private const val LINKED = "/.git/worktrees/"
private const val LOCATION = "gitdir"

/** An absolute path in a shell command: from a slash that starts a word up to whitespace, a quote or an operator. */
private val PATHS = Regex("""(?<![\w./~-])/[^\s'"`;&|()<>$*?\\]+""")

/** A change of directory in a shell command: the command, and the word after it when it has one. */
private val CHANGE = Regex("""(?:^|[;&|(\n])\s*(cd|pushd|popd)\b[ \t]*([^\s;&|()<>]*)""")

/** A `cd` target only the shell can resolve: none, which is the home directory, the previous directory, or a word with an expansion in it. */
private val SHELL_ONLY = Regex("""^-?$|[`$*?\[{~]""")
