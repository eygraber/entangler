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

import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.Printed
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.isResource
import com.toasttab.entangler.monotonic
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.readText

/**
 * What git reports about a worktree: its commit and the files that differ from it.
 *
 * @property commit the commit the worktree is at, or null when git names none
 * @property present the differing files that exist, relative to the worktree
 * @property whole whether [present] holds every such file: of the files in new directories it holds so many at most
 */
internal class TreeState(
    val commit: String?,
    val present: List<String>,
    val whole: Boolean
)

/** A commit made in a worktree and the files it changed that it did not delete. */
internal class Commit(
    val id: String,
    val files: List<String>
)

/**
 * What a branch changes.
 *
 * @property base the commit at which the branch left the default branch of `origin`
 * @property files the files that differ from [base] and exist, committed or not, relative to the worktree
 */
internal class BranchChanges(
    val base: String,
    val files: List<String>
)

/**
 * What a look at a checkout found that a shell command may have changed.
 *
 * @property commit the commit the checkout is at once every file committed here was taken in, and until then the commit the
 * look started from
 * @property changed the source files a commit made here changed, or that differ from the checkout's commit, and that were
 * modified since they were last taken in, each with the content it had before, or null when it did not exist
 * @property modified when each file in [changed] was last modified
 * @property differing every file that differs from the checkout's commit and exists
 */
internal class Survey(
    val commit: String?,
    val changed: Map<String, String?>,
    val modified: Map<String, FileTime>,
    val differing: Set<String>
) {
    /** Whether the look left nothing for the next one: it takes in so many files at most. */
    val whole = changed.size < MAX_DISCOVERED
}

/** Whether the file at [relPath] is one the analyzers read. */
internal fun isSource(relPath: String): Boolean =
    SOURCE_SUFFIXES.any(relPath::endsWith) || isResource(relPath)

/** What [file] holds, or null when it is no regular file or holds more than an analyzer is given. */
internal fun readSource(file: Path): String? =
    runCatching { file.takeIf { Files.isRegularFile(it) && Files.size(it) <= MAX_FILE_BYTES }?.readText() }.getOrNull()

/**
 * Asks git for whole untracked directories, which it answers from its untracked cache, then lists the files inside those few.
 * Asking for every untracked file instead makes git walk the whole tree.
 *
 * @return null when git cannot report on [root]
 */
internal fun readTreeState(root: Path): TreeState? {
    val status = git(root, listOf("status", "--porcelain=v2", "--branch", "--no-renames", "--untracked-files=normal", "-z")) ?: return null
    val present = mutableListOf<String>()
    val directories = mutableListOf<String>()
    var commit: String? = null
    for (record in status.split(NUL)) {
        val fieldsBeforePath = record.firstOrNull()?.let(FIELDS_BEFORE_PATH::get)
        if (fieldsBeforePath == null) {
            if (record.startsWith(COMMIT_HEADER)) {
                commit = record.removePrefix(COMMIT_HEADER).takeIf(COMMIT_ID::matches)
            }
            continue
        }
        val path = record.split(' ', limit = fieldsBeforePath + 1).getOrNull(fieldsBeforePath) ?: continue
        if (path.endsWith('/')) {
            directories += path
            continue
        }
        if (record[0] == UNTRACKED || 'D' !in record.substring(2, 4)) {
            present += path
        }
    }
    val inside =
        if (directories.isEmpty()) {
            emptyList()
        } else {
            (git(root, listOf("ls-files", "--others", "--exclude-standard", "-z", "--") + directories) ?: return null)
                .split(NUL)
                .filter(String::isNotEmpty)
        }
    return TreeState(commit, present + inside.take(UNTRACKED_LIMIT), inside.size <= UNTRACKED_LIMIT)
}

/**
 * The git directory of the checkout at [root]: `.git` itself, or the directory that the `.git` file of a linked worktree or a
 * submodule names, which git may have written relative to the checkout. Null when [root] is no checkout.
 */
internal fun gitDirectory(root: Path): Path? {
    val dotGit = root.resolve(".git")
    return when {
        Files.isDirectory(dotGit) -> dotGit

        Files.isRegularFile(dotGit) ->
            runCatching { Files.readAllLines(dotGit) }
                .getOrDefault(emptyList())
                .firstOrNull { it.startsWith(GIT_DIRECTORY) }
                ?.removePrefix(GIT_DIRECTORY)
                ?.trim()
                ?.let { root.resolve(it).normalize() }

        else -> null
    }
}

/**
 * Whether a merge, rebase, cherry-pick or revert is unfinished in the worktree at [root]. Until it ends, what differs from the
 * worktree's commit is git's doing, conflict markers included.
 */
internal fun operationUnderWay(root: Path): Boolean =
    gitDirectory(root)?.let { directory -> UNFINISHED.any { Files.exists(directory.resolve(it)) } } == true

/**
 * Whether a git command holds the index of the worktree at [root], as a checkout, reset, merge or stash does for as long as it
 * rewrites the working tree. A command that died without letting go holds it until its lock file is removed.
 */
internal fun rewriting(root: Path): Boolean =
    gitDirectory(root)?.let { Files.exists(it.resolve(INDEX_LOCK)) } == true

/**
 * What a shell command may have changed in the checkout at [root]: the source files changed by commits made here since it was
 * at [since], and the ones that differ from its commit and were modified after [entered]. A file [seen] has a time for counts
 * only when it was modified after that. A look takes in so many files at a time and leaves the rest to the next.
 *
 * @return null when git cannot report on the checkout, or a merge or rebase is unfinished in it
 */
internal fun readSurvey(root: Path, since: String?, entered: FileTime, seen: Map<String, FileTime>): Survey? {
    val survey =
        runCatching {
            if (operationUnderWay(root)) {
                return null
            }
            val tree = readTreeState(root) ?: return null
            val commits = if (since != null && tree.commit != null && tree.commit != since) readCommitsSince(root, since) else emptyList()
            val changed = linkedMapOf<String, String?>()
            val modified = mutableMapOf<String, FileTime>()
            var passed = true
            for ((files, revision, floor) in commits.map { Triple(it.files, "${it.id}^", null) } + Triple(tree.present, "HEAD", entered)) {
                val fresh =
                    files.filter { isSource(it) && it !in changed }.mapNotNull { relPath ->
                        val written = runCatching { Files.getLastModifiedTime(root.resolve(relPath)) }.getOrNull()
                        val after = seen[relPath] ?: floor
                        written?.takeIf { after == null || it > after }?.let { relPath to it }
                    }
                val taken = fresh.take(MAX_DISCOVERED - changed.size)
                val before = readCommitted(root, revision, taken.map { it.first }) ?: return null
                taken.forEach { (relPath, written) ->
                    changed[relPath] = before[relPath]
                    modified[relPath] = written
                }
                passed = passed && (floor != null || taken.size == fresh.size)
            }
            Survey(tree.commit.takeIf { passed } ?: since, changed, modified, tree.present.toSet())
        }
    return survey.getOrNull()
}

/** The commit the worktree at [root] is at, or null when git names none. */
internal fun readHead(root: Path): String? =
    git(root, listOf("rev-parse", "--verify", "--quiet", "HEAD"))?.trim()?.takeIf(COMMIT_ID::matches)

/**
 * The commits made in the worktree at [root] since it was at [since], oldest first, read from the record git keeps of where HEAD
 * has been. A checkout, pull, rebase or reset in between moves HEAD without being a commit made here, so it adds nothing.
 *
 * @return nothing when that record no longer reaches back to [since]
 */
internal fun readCommitsSince(root: Path, since: String): List<Commit> {
    val moves =
        git(root, listOf("reflog", "show", "-n", REFLOG_LIMIT.toString(), "--format=%H %gs", "HEAD"))
            ?.lines()
            .orEmpty()
            .filter(String::isNotEmpty)
    val after = moves.takeWhile { !it.startsWith(since) }
    if (after.size == moves.size) {
        return emptyList()
    }
    return after.filter { move -> COMMIT_MOVES.any(move.substringAfter(' ')::startsWith) }.reversed().map { move ->
        val id = move.substringBefore(' ')
        val files = git(root, listOf("diff-tree", "--no-commit-id", "--name-only", "--no-renames", "--diff-filter=d", "-r", "-z", id))
        Commit(id, files.orEmpty().split(NUL).filter(String::isNotEmpty))
    }
}

/** @return null when git cannot say where the branch at [root] left the default branch of `origin` */
internal fun readBranchChanges(root: Path, tree: TreeState): BranchChanges? {
    val upstream = git(root, listOf("symbolic-ref", "--quiet", "refs/remotes/origin/HEAD"))?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val base = git(root, listOf("merge-base", "HEAD", upstream))?.trim()?.takeIf(COMMIT_ID::matches) ?: return null
    val committed = git(root, listOf("diff", "--name-only", "--no-renames", "--diff-filter=d", "-z", base, "HEAD")) ?: return null
    return BranchChanges(base, (committed.split(NUL).filter(String::isNotEmpty) + tree.present).distinct())
}

/**
 * The names of the files that the baseline entries the checkout at [root] has added to or taken out of [baseline] since [base]
 * are about, where [about] reads the files a line's entries are about. Null when git cannot say.
 */
internal fun readBaselineChanges(root: Path, base: String, baseline: String, about: (String) -> List<String>): Set<String>? {
    val diff = git(root, listOf("diff", "--unified=0", "--no-renames", base, "--", baseline)) ?: return null
    return diff
        .lineSequence()
        .filter { (it.startsWith("+") || it.startsWith("-")) && !it.startsWith("+++") && !it.startsWith("---") }
        .flatMap { line -> about(line).map { it.substringAfterLast('/') } }
        .toSet()
}

/** The files the checkout at [root] has deleted since [base], or null when git cannot say. */
internal fun readDeleted(root: Path, base: String): List<String>? =
    git(root, listOf("diff", "--name-only", "--no-renames", "--diff-filter=D", "-z", base))?.split(NUL)?.filter(String::isNotEmpty)

/**
 * The content each of [paths] has at [revision], from one git process. Paths that revision does not have are left out. Git
 * answers for a file it cannot read as for one the revision does not have, so the files it gave nothing for are looked up in
 * the revision's tree.
 *
 * @return null when git cannot say, or cannot read a file the revision has
 */
internal fun readCommitted(root: Path, revision: String, paths: List<String>): Map<String, String>? {
    if (paths.isEmpty()) {
        return emptyMap()
    }
    val requests = paths.joinToString("") { "$revision:$it\n" }.toByteArray()
    val contents = run(root, listOf("cat-file", "--batch"), emptyMap(), requests)?.let { committed(it, paths) } ?: return null
    val unread = paths - contents.keys
    val listed = if (unread.isEmpty()) null else git(root, listOf("--literal-pathspecs", "ls-tree", "-z", revision, "--") + unread)
    val blobs = listed.orEmpty().split(NUL).filter { " blob " in it.substringBefore('\t') }.map { it.substringAfter('\t') }
    return contents.takeIf { blobs.none(unread::contains) }
}

/** Reads `git cat-file --batch` output: per request either `<name> missing` or `<id> <type> <bytes>` followed by the content. */
private fun committed(output: ByteArray, paths: List<String>): Map<String, String> {
    val contents = mutableMapOf<String, String>()
    var position = 0
    for (path in paths) {
        val lineEnd = (position until output.size).firstOrNull { output[it] == LINE_FEED } ?: break
        val header = String(output, position, lineEnd - position, Charsets.UTF_8)
        position = lineEnd + 1
        if (header.endsWith(" missing")) {
            continue
        }
        val (_, type, bytes) = header.split(' ')
        if (type == "blob") {
            contents[path] = String(output, position, bytes.toInt(), Charsets.UTF_8)
        }
        position += bytes.toInt() + 1
    }
    return contents
}

/** What `git` prints for [arguments] in the checkout at [root], with [environment] added to the worker's, or null when it fails. */
internal fun git(root: Path, arguments: List<String>, environment: Map<String, String> = emptyMap()): String? =
    run(root, arguments, environment, null)?.toString(Charsets.UTF_8)

/**
 * What `git` prints for [arguments] in the checkout at [root] when given [input], or null when it fails or takes too long. Every
 * git the worker runs has a time limit: one that hangs would hold up the session that waits for it for as long as the worker
 * runs.
 */
private fun run(root: Path, arguments: List<String>, environment: Map<String, String>, input: ByteArray?): ByteArray? =
    output(listOf("git", "-C", root.toString(), "--no-optional-locks") + arguments, environment, input, GIT_LIMIT)

/**
 * What [command] prints when given [input], with [environment] added to the worker's. Null when it fails, or when it has not
 * ended and closed its output within [limit]: it is then ended along with the processes it started.
 */
internal fun output(command: List<String>, environment: Map<String, String>, input: ByteArray?, limit: Duration): ByteArray? =
    runCatching { execute(command, null, environment, input, limit, errors = false).takeIf { it.exit == 0 }?.output }.getOrNull()

/**
 * Runs [command] in [directory], or in the worker's own when that is null, with [environment] added to the worker's and [input]
 * on its input. A command that has not ended and closed its output within [limit] is ended along with the processes it started.
 *
 * @param errors whether to keep what the command writes to its error output
 */
internal fun execute(
    command: List<String>,
    directory: Path?,
    environment: Map<String, String>,
    input: ByteArray?,
    limit: Duration,
    errors: Boolean,
): Printed {
    val builder = ProcessBuilder(command).directory(directory?.toFile())
    if (!errors) {
        builder.redirectError(ProcessBuilder.Redirect.DISCARD)
    }
    if (input == null) {
        builder.redirectInput(ProcessBuilder.Redirect.from(NOTHING))
    }
    builder.environment() += environment
    val deadline = monotonic() + limit
    val process = builder.start()
    try {
        if (input != null) {
            PIPES.execute {
                try {
                    process.outputStream.use { it.write(input) }
                } catch (_: IOException) {
                }
            }
        }
        val said = if (errors) CompletableFuture.supplyAsync({ process.errorStream.readAllBytes() }, PIPES) else null
        val printed = CompletableFuture.supplyAsync({ process.inputStream.readAllBytes() }, PIPES).get(limit.toNanos(), TimeUnit.NANOSECONDS)
        if (!process.waitFor((deadline - monotonic()).toNanos(), TimeUnit.NANOSECONDS)) {
            return Printed(TIMED_OUT, printed, "")
        }
        val told = said?.get((deadline - monotonic()).toNanos(), TimeUnit.NANOSECONDS)?.toString(Charsets.UTF_8).orEmpty()
        return Printed(process.exitValue(), printed, told)
    } catch (_: TimeoutException) {
        return Printed(TIMED_OUT, ByteArray(0), "")
    } finally {
        if (process.isAlive) {
            process.descendants().forEach(ProcessHandle::destroyForcibly)
            process.destroyForcibly()
        }
    }
}

/** An input for a process that is to read nothing. */
internal val NOTHING = File("/dev/null")
private val PIPES = Executors.newVirtualThreadPerTaskExecutor()
private val GIT_LIMIT = Duration.ofSeconds(10)

internal const val NUL = '\u0000'
private const val LINE_FEED: Byte = 10
private const val UNTRACKED_LIMIT = 5_000
private const val MAX_DISCOVERED = 40
private const val MAX_FILE_BYTES = 1_000_000L
private val SOURCE_SUFFIXES = listOf(KOTLIN, ".kts", ".java", ".proto", ".toml", ".gradle")
private const val UNTRACKED = '?'
private const val COMMIT_HEADER = "# branch.oid "
private const val GIT_DIRECTORY = "gitdir: "
private const val INDEX_LOCK = "index.lock"
private val UNFINISHED = listOf("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-merge", "rebase-apply")
private const val REFLOG_LIMIT = 40
private val COMMIT_ID = Regex("[a-f0-9]{40,64}")
private val COMMIT_MOVES = listOf("commit", "cherry-pick")

/** In `git status --porcelain=v2`, how many space-separated fields come before the path, by the entry's first character. */
private val FIELDS_BEFORE_PATH = mapOf('1' to 8, 'u' to 10, UNTRACKED to 1)
