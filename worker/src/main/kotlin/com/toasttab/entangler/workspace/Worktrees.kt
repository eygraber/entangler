package com.toasttab.entangler.workspace

import com.toasttab.entangler.FRESH_MILLIS
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Home
import com.toasttab.entangler.json
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

/** A registered repository: its main checkout, its profile, and where to look for build outputs it does not have itself. */
internal class Repo(val main: Path, val profile: Profile, private val donorMain: Path) {
    @Volatile
    private var listed: Pair<Long, List<Path>> = 0L to emptyList()

    /** The main checkout and linked worktrees of the donor repository, read from git's own bookkeeping. */
    fun donors(): List<Path> {
        val (at, known) = listed
        if (System.currentTimeMillis() - at < 60_000) {
            return known
        }
        val all = checkouts(donorMain)
        listed = System.currentTimeMillis() to all
        return all
    }

    /** This repository's main checkout and its linked worktrees. */
    fun own(): List<Path> =
        if (donorMain == main) donors() else checkouts(main)

    private fun checkouts(main: Path): List<Path> =
        listOf(main) +
            main.resolve(".git/worktrees").takeIf { it.isDirectory() }?.listDirectoryEntries().orEmpty().mapNotNull { entry ->
                entry.resolve("gitdir").takeIf { it.isRegularFile() }?.readText()?.trim()?.let { Path.of(it).parent }?.takeIf { it.isDirectory() }
            }
}

internal class Worktree(val root: Path, val repo: Repo) {
    val profile: Profile = repo.profile
    private val modules = Fresh<String, String>(FRESH_MILLIS)

    /** This worktree first, then every donor. */
    fun buildRoots(): List<Path> =
        listOf(root) + repo.donors().filter { it != root }

    /** The directory of the Gradle module that owns [relPath], relative to the root, or null for files outside any module. */
    fun moduleOf(relPath: String): String? =
        modules.get(relPath.substringBeforeLast('/', "")) { start ->
            var directory = start
            while (directory.isNotEmpty() && !root.resolve("$directory/build.gradle.kts").exists() && !root.resolve("$directory/build.gradle").exists()) {
                directory = directory.substringBeforeLast('/', "")
            }
            directory
        }.ifEmpty { null }
}

/** Maps a file to the registered worktree that contains it. Files anywhere else are never read. */
internal class Worktrees(private val home: Home) {
    private val byRoot = ConcurrentHashMap<Path, Worktree>()
    private val roots = Fresh<Path, Path>(FRESH_MILLIS)
    private val stamps = Fresh<Path, String>(FRESH_MILLIS)

    @Volatile
    private var loaded: Pair<String, List<Repo>> = "" to emptyList()

    fun repos(): List<Repo> {
        val file = home.repos
        val stamp = stamps.get(file) { if (it.exists()) "${Files.getLastModifiedTime(it).toMillis()}:${Files.size(it)}" else "" }
        val (known, repos) = loaded
        if (stamp == known) {
            return repos
        }
        val entries = if (stamp.isEmpty()) emptyList() else (runCatching { json.parseToJsonElement(file.readText()) }.getOrNull() as? JsonArray).orEmpty()
        val parsed =
            entries.filterIsInstance<JsonObject>().mapNotNull { entry ->
                val root = entry.str("root")?.let(Path::of) ?: return@mapNotNull null
                val profile = home.profiles.resolve("${entry.str("profile")}.json").takeIf { it.exists() }?.let { parseObject(it.readText()) } ?: return@mapNotNull null
                Repo(root, Profile(profile), entry.str("donorsFrom")?.let(Path::of) ?: root)
            }
        byRoot.clear()
        loaded = stamp to parsed
        return parsed
    }

    /** Has the next [repos] read the registrations again, for a caller that has just changed them. */
    fun forget() {
        stamps.clear()
    }

    fun find(file: Path): Pair<Worktree, String>? {
        val absolute = file.toAbsolutePath().normalize()
        val root = roots.get(absolute.parent ?: return null, ::checkout).takeIf { it != NOWHERE } ?: return null
        val worktree = worktree(root, root.resolve(".git")) ?: return null
        val relPath = root.relativize(absolute).toString()
        if (worktree.profile.exclude.any { relPath.startsWith(it) } || "/build/" in "/$relPath") {
            return null
        }
        return worktree to relPath
    }

    /** The closest directory at or above [start] that is a git checkout. */
    private fun checkout(start: Path): Path {
        var directory: Path? = start
        while (directory != null && !directory.resolve(".git").exists()) {
            directory = directory.parent
        }
        return directory ?: NOWHERE
    }

    fun at(directory: Path): Worktree? =
        find(directory.resolve("probe"))?.first

    /** The registered checkouts whose root [text] names, such as a shell command that changes into one. */
    fun named(text: String): List<Worktree> {
        val expanded = text.replace("~/", "$USER_HOME/").replace("\$HOME/", "$USER_HOME/")
        return repos().flatMap { it.own() }.filter { names(expanded, it.toString()) }.mapNotNull(::at)
    }

    private fun names(text: String, root: String): Boolean {
        var index = text.indexOf(root)
        while (index >= 0) {
            val next = text.getOrNull(index + root.length)
            if (next == null || !(next.isLetterOrDigit() || next in PATH_NAME_CHARACTERS)) {
                return true
            }
            index = text.indexOf(root, index + 1)
        }
        return false
    }

    private fun worktree(root: Path, marker: Path): Worktree? {
        val repos = repos()
        byRoot[root]?.let { return it }
        val main =
            if (marker.isDirectory()) {
                root
            } else {
                val gitDir = marker.readText().substringAfter("gitdir:").trim()
                Path.of(gitDir.substringBefore("/.git/worktrees/"))
            }
        val repo = repos.firstOrNull { it.main == main } ?: return null
        return Worktree(root, repo).also { byRoot[root] = it }
    }
}

private val NOWHERE: Path = Path.of("")
private val USER_HOME: String = System.getProperty("user.home")
private const val PATH_NAME_CHARACTERS = "-_."
