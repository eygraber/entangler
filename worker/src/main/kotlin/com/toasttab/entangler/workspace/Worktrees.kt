package com.toasttab.entangler.workspace

import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

/** A repository, named by its main checkout. */
internal class Repo(
    val main: Path
) {
    private val listed = Fresh<Path, List<Path>>(CHECKOUTS)

    /**
     * The main checkout and its linked worktrees, read from git's own bookkeeping at most once a minute. A build output one of
     * them lacks can come from another.
     */
    fun checkouts(): List<Path> =
        listed.get(main) {
            listOf(main) +
                main.resolve(".git/worktrees").takeIf { it.isDirectory() }?.listDirectoryEntries().orEmpty().mapNotNull { entry ->
                    entry.resolve("gitdir").takeIf {
                        it.isRegularFile()
                    }?.readText()?.trim()?.let { Path.of(it).parent }?.takeIf { it.isDirectory() }
                }
        }
}

internal class Worktree(
    val root: Path,
    val repo: Repo
) {
    private val modules = Fresh<String, String>(FRESH)

    /** This worktree first, then the repository's others. */
    fun buildRoots(): List<Path> =
        listOf(root) + repo.checkouts().filter { it != root }

    /** The closest directory above [relPath] that has a build script, relative to the root, or null when only the root has one. */
    fun moduleOf(relPath: String): String? =
        modules.get(relPath.substringBeforeLast('/', "")) { start ->
            var directory = start
            while (directory.isNotEmpty() && !root.resolve("$directory/build.gradle.kts").exists() &&
                !root.resolve("$directory/build.gradle").exists()
            ) {
                directory = directory.substringBeforeLast('/', "")
            }
            directory
        }.ifEmpty { null }
}

/**
 * Maps a file to the worktree that contains it: the closest git checkout above it, when that has a Gradle wrapper at its root.
 * Files anywhere else are never read.
 */
internal class Worktrees {
    private val repos = ConcurrentHashMap<Path, Repo>()
    private val byRoot = ConcurrentHashMap<Path, Worktree>()
    private val roots = Fresh<Path, Path>(FRESH)

    /** The repositories that held something asked about since the worker started. */
    fun repos(): List<Repo> =
        repos.values.sortedBy { it.main }

    fun find(file: Path): Pair<Worktree, String>? {
        val absolute = file.toAbsolutePath().normalize()
        val worktree = at(absolute.parent ?: return null) ?: return null
        val relPath = worktree.root.relativize(absolute).toString()
        if ("/build/" in "/$relPath") {
            return null
        }
        return worktree to relPath
    }

    /** The worktree that holds [directory], which need not exist. */
    fun at(directory: Path): Worktree? =
        roots.get(directory.toAbsolutePath().normalize(), ::checkout).takeIf { it != NOWHERE }?.let(::worktree)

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

    /** The closest git checkout at or above [start] when it has a Gradle wrapper, else nowhere. */
    private fun checkout(start: Path): Path {
        var directory: Path? = start
        while (directory != null && !directory.resolve(".git").exists()) {
            directory = directory.parent
        }
        return directory?.takeIf { it.resolve(WRAPPER).exists() } ?: NOWHERE
    }

    private fun worktree(root: Path): Worktree =
        byRoot.computeIfAbsent(root) {
            val marker = root.resolve(".git")
            val gitDirectory = if (marker.isDirectory()) {
                null
            } else {
                runCatching {
                    marker.readText()
                }.getOrNull()?.substringAfter("gitdir:")?.trim()
            }
            val main = gitDirectory?.takeIf { LINKED in it }?.let { Path.of(it.substringBefore(LINKED)) } ?: root
            Worktree(root, repos.computeIfAbsent(main, ::Repo))
        }
}

private val NOWHERE: Path = Path.of("")
private val USER_HOME: String = System.getProperty("user.home")
private const val LINKED = "/.git/worktrees/"
private val CHECKOUTS = Duration.ofMinutes(1)

/** An absolute path in a shell command: from a slash that starts a word up to whitespace, a quote or an operator. */
private val PATHS = Regex("""(?<![\w./~-])/[^\s'"`;&|()<>$*?\\]+""")

/** A change of directory in a shell command: the command, and the word after it when it has one. */
private val CHANGE = Regex("""(?:^|[;&|(\n])\s*(cd|pushd|popd)\b[ \t]*([^\s;&|()<>]*)""")

/** A `cd` target only the shell can resolve: none, which is the home directory, the previous directory, or a word with an expansion in it. */
private val SHELL_ONLY = Regex("""^-?$|[`$*?\[{~]""")
