package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Home
import com.toasttab.entangler.Settings
import com.toasttab.entangler.workspace.KOTLIN
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries

/**
 * The jars a sync reported for an analyzer, as they are now.
 *
 * @property stamp names the files as they are
 * @property missing the first that is gone, as the sync reported it, or null when all are there
 */
internal class Jars(
    val files: List<Path>,
    val stamp: String,
    val missing: String?
)

/** What every analyzer adapter needs from the worker. */
internal class Host(
    val home: Home,
    val settings: Settings,
    val toolchain: Toolchain,
    val wirings: Wirings,
    val models: ModuleModels,
    val baselines: Baselines,
    val shadows: Shadows,
    val disk: Disk,
) {
    private val differing = Fresh<Path, List<String>>(FRESH)
    private val written = Fresh<Path, Long>(FRESH)
    private val reported = Fresh<Pair<Worktree, List<String>>, Jars>(FRESH)

    /**
     * The jars a sync reported as [paths], which the build of [worktree] resolved: one Gradle fetched is where its cache holds
     * it, and one built in the repository is this worktree's copy, else the most recently built copy among the donors.
     */
    fun jars(worktree: Worktree, paths: List<String>): Jars =
        reported.get(worktree to paths) {
            val files = paths.map { if (it.startsWith('/')) Path.of(it) else toolchain.built(worktree, it) ?: worktree.root.resolve(it) }
            Jars(files, disk.stamp(files), paths.zip(files).firstOrNull { (_, file) -> !disk.exists(file) }?.first)
        }

    /** The files of [worktree] that git says differ from its commit and exist, relative to it. Empty when git cannot say. */
    fun differing(worktree: Worktree): List<String> =
        differing.get(worktree.root) { readTreeState(it)?.present.orEmpty() }

    /**
     * When something a build generates code from was last written in the module at [directory]: the newest of its build
     * scripts and of the files and directories under its `src` that are not Kotlin, in epoch milliseconds, or 0 when there are
     * none.
     */
    fun generatedFrom(directory: Path): Long =
        written.get(directory) { module ->
            val scripts = runCatching { module.listDirectoryEntries("*.gradle*") }.getOrDefault(emptyList())
            val sources =
                runCatching {
                    Files.walk(module.resolve("src")).use { walked -> walked.filter { !it.toString().endsWith(KOTLIN) }.toList() }
                }.getOrDefault(emptyList())
            (scripts + sources).maxOfOrNull { it.toFile().lastModified() } ?: 0
        }

    /** The classpath that the source set of the target's module compiles against. Calls [otherwise] with the reason when there is none. */
    inline fun classpath(target: Target, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
        val worktree = target.worktree
        val owner = wirings.of(worktree).owner(target.relPath)
        val module = owner?.dir?.takeIf { it.isNotEmpty() } ?: otherwise(Plan.Skip("module", "not inside a synced Gradle module"))
        val sources = sourcesOf(target.relPath, module)
        val missing =
            if (owner.lint == null) {
                "$module does not run Android lint, whose model is where a classpath comes from"
            } else {
                "no worktree has built a lint model that covers $module/$sources"
            }
        return models.find(worktree, module, sources) ?: otherwise(Plan.Skip("classpath", missing))
    }

    /**
     * Whether [classpath] is still what the target compiles against and all of it is there. While a build is rewriting a
     * module's models and classes it is not, and what was compiled against it in the meantime says nothing.
     */
    fun steady(target: Target, classpath: ModuleClasspath): Boolean =
        classpath.entries.all(disk::exists) && classpath(target) { return false }.stamp == classpath.stamp

    /** Whether [classpath], which the target compiles against for another [variant] than the usual one, is still that and whole. */
    fun steady(target: Target, classpath: ModuleClasspath, variant: String): Boolean =
        classpath.entries.all(disk::exists) &&
            models.of(target.worktree, classpath.module, sourcesOf(target.relPath, classpath.module), variant)?.stamp == classpath.stamp

    /**
     * The classpaths to lint the target against: one for each variant the worktree's commands have asked lint for, and the one
     * [classpath] gives while none has.
     */
    inline fun classpaths(target: Target, otherwise: (Plan.Skip) -> Nothing): List<ModuleClasspath> {
        val usual = classpath(target, otherwise)
        return models.asked(target.worktree, usual.module, sourcesOf(target.relPath, usual.module)).ifEmpty { listOf(usual) }
    }
}

/** The directory, relative to the module at [module], of the source set that holds the file at [relPath]: `src/main` and the like. */
internal fun sourcesOf(relPath: String, module: String): String {
    val inside = relPath.removePrefix("$module/")
    return if (inside.startsWith("src/")) inside.split('/').take(2).joinToString("/") else inside.substringBefore('/')
}
