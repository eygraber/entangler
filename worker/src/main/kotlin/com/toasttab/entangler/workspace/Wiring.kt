package com.toasttab.entangler.workspace

import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import java.time.Instant

/** Ant-style include and exclude patterns, as Gradle applies them to a path relative to a directory. No includes allows every path. */
internal class Patterns(
    includes: List<String>,
    excludes: List<String>
) {
    private val included = includes.map(::antRegex)
    private val excluded = excludes.map(::antRegex)

    fun allow(path: String): Boolean =
        (included.isEmpty() || included.any { it.matches(path) }) && excluded.none { it.matches(path) }
}

/** `**` stands for any number of directories, `*` and `?` stay inside one name, and a trailing `/` means everything below. */
internal fun antRegex(pattern: String): Regex {
    val parts = (if (pattern.endsWith('/')) "$pattern**" else pattern).split('/')
    return Regex(
        buildString {
            parts.forEachIndexed { index, part ->
                val last = index == parts.lastIndex
                if (part == "**") {
                    append(if (last) ".*" else "(?:[^/]+/)*")
                } else {
                    append(part.split('*').joinToString("[^/]*") { name -> name.split('?').joinToString("[^/]") { Regex.escape(it) } })
                    if (!last) {
                        append('/')
                    }
                }
            }
        }
    )
}

/** Files a Gradle task reads: the file at [path], or what is under the directory at [path] and passes [patterns]. */
internal class Tree(
    val path: String,
    val patterns: Patterns
) {
    /** [relPath] relative to this tree when the tree holds it, else null. */
    fun inside(relPath: String): String? {
        val inside =
            when {
                relPath == path -> return relPath.substringAfterLast('/')
                path.isEmpty() -> relPath
                relPath.startsWith(path) && relPath[path.length] == '/' -> relPath.substring(path.length + 1)
                else -> return null
            }
        return inside.takeIf(patterns::allow)
    }

    fun covers(relPath: String): Boolean =
        inside(relPath) != null
}

/**
 * One detekt task of a project. Paths are relative to the checkout.
 *
 * @property typed whether it runs with type resolution
 * @property checked whether the project's `check` task runs it
 * @property compiler what the Kotlin compile task of the same sources compiles with, or null when the sync did not report it
 */
internal class DetektTask(
    val name: String,
    val typed: Boolean,
    val checked: Boolean,
    val configs: List<String>,
    val baseline: String?,
    val buildUponDefaultConfig: Boolean,
    val jvmTarget: String?,
    val compiler: CompilerSettings?,
    private val sources: List<Tree>,
    private val patterns: Patterns,
) {
    fun covers(relPath: String): Boolean =
        sources.any { tree -> tree.inside(relPath)?.let(patterns::allow) == true }

    /** Whether this task is set up as [other] is, whatever each reads. */
    fun configuredLike(other: DetektTask): Boolean =
        configs == other.configs && baseline == other.baseline && buildUponDefaultConfig == other.buildUponDefaultConfig
}

/**
 * What a Kotlin compile task gives the compiler beside its classpath and JVM target.
 *
 * @property arguments the compiler arguments, with the opt-ins and the explicit API mode as arguments
 * @property plugins the jars of its compiler plugins, as a sync reports jars
 * @property pluginOptions each as `plugin:<plugin id>:<key>=<value>`, a path inside the checkout starting with [CHECKOUT]
 * @property unable why Gradle could not resolve the plugins, or null when it could
 */
internal data class CompilerSettings(
    val languageVersion: String?,
    val apiVersion: String?,
    val arguments: List<String>,
    val plugins: List<String>,
    val pluginOptions: List<String>,
    val unable: String?,
) {
    companion object {
        /** What stands for the checkout's directory, with the separator after it, in a plugin option. */
        const val CHECKOUT = "<checkout>/"
    }
}

/**
 * The detekt tasks that stand for what the build enforces. The detekt plugin also registers a task per source set or variant,
 * which nothing runs unless the build says so.
 *
 * @property plugins rule jars built in the repository, as paths, and published ones, as coordinates
 * @property classpath the jars the build runs detekt from, as its Gradle resolved them: one built in the repository relative to
 * the checkout, and one Gradle fetched where its cache holds it
 * @property pluginClasspath the jars of the rules the build adds to detekt, resolved likewise
 * @property unable why Gradle could not resolve those jars, or null when it did
 * @property plain the tasks without type resolution that `check` runs, or all of them when it runs none
 * @property typed the tasks with type resolution that `check` runs, and those set up differently from every task without it,
 * which is how a build sets up one that it runs by name
 */
internal class DetektWiring(
    val version: String?,
    val plugins: List<String>,
    val classpath: List<String>,
    val pluginClasspath: List<String>,
    val unable: String?,
    tasks: List<DetektTask>
) {
    private val untyped = tasks.filter { !it.typed }.sortedBy { it.name }
    val plain: List<DetektTask> = untyped.filter { it.checked }.ifEmpty { untyped }
    val typed: List<DetektTask> = tasks.filter { it.typed && (it.checked || untyped.none(it::configuredLike)) }.sortedBy { it.name }

    fun task(relPath: String, typed: Boolean): DetektTask? =
        tasks(typed).firstOrNull { it.covers(relPath) }

    /** Whether the tasks of a kind are all set up alike, so that the one a file is checked as stands for any that covers it. */
    fun alike(typed: Boolean): Boolean =
        tasks(typed).let { tasks -> tasks.all { it.configuredLike(tasks.first()) } }

    private fun tasks(typed: Boolean): List<DetektTask> =
        if (typed) this.typed else plain
}

/**
 * What one variant of a project compiles against otherwise than the usual one, as a sync resolved both. A library from a
 * repository is `library:<group>:<name>` and each of its jars' paths, and a project of the build is `project:<path>`.
 *
 * @property lacks what the usual variant compiles against and this one does not
 * @property has what this one compiles against and the usual variant does not
 */
internal class Apart(
    val lacks: List<String>,
    val has: List<String>
)

/**
 * What tells the compile classpaths of a project's variants apart.
 *
 * @property from the usual variant, which the others are told apart from, as the build names its configurations
 * @property kinds for the main sources as `main` and the unit tests as `test`, each other variant that compiles against
 * something else than the usual one, by the variant's name
 */
internal class VariantsApart(
    val from: String,
    val kinds: Map<String, Map<String, Apart>>
)

/**
 * @property agp the Android Gradle plugin's version, which decides lint's unless [version] overrides it
 * @property models where the project's build writes its lint models, relative to the checkout, the usual variant first
 * @property libraries what the project's sources compile against now where a lint model does not say, by kind of source set:
 * `main` and `test` when its build script was written after those models, and `androidTest` and `screenshotTest` when the
 * project has such sources. Each is a jar's path, or `project:<path>` for a project of the build
 * @property apart what tells the compile classpaths of the project's variants apart, or null when a sync found nothing that does
 * @property variants the variants each of the project's tasks that run nothing but lint runs it for, by the task's name
 * @property groovy the jars of the Groovy the build's Gradle runs on, with which lint reads a Groovy build script
 * @property classpath the jars the Android Gradle plugin runs lint from, as the build's Gradle resolved them
 * @property unable why Gradle could not resolve those jars, or null when it did
 * @property dependencies whether the project's lint also judges the projects it depends on, as part of itself
 */
internal class LintWiring(
    val agp: String?,
    val version: String?,
    val checks: List<String>,
    val config: String?,
    val baseline: String?,
    val models: List<String>,
    val libraries: Map<String, List<String>>,
    val apart: VariantsApart?,
    val variants: Map<String, List<String>>,
    val groovy: List<String>,
    val classpath: List<String>,
    val unable: String?,
    val dependencies: Boolean,
) {
    /** The lint version the project runs: the one its build names, else the one of its Android Gradle plugin. */
    val runs: String? = version ?: agp?.let(::lintVersion)
}

/**
 * An analyzer as a project's build resolved it.
 *
 * @property jars the jars it runs from, as the sync reported them
 * @property unable why Gradle could not resolve them, or null when it did
 */
internal data class ResolvedTool(
    val name: String,
    val version: String?,
    val jars: List<String>,
    val unable: String?
)

/** One step of a Spotless format, with the id its state has in the build's model. */
internal class SpotlessStep(
    val name: String,
    val state: String
)

/**
 * One Spotless format of a project.
 *
 * @property ending the line ending Spotless leaves in the format's files, by the name Spotless has for it
 * @property unable why the sync could not read the format's steps, or null when it read them
 * @property targets what the format reads before its exclusions
 */
internal class SpotlessFormat(
    val name: String,
    val ending: String,
    val encoding: String,
    val targets: List<Tree>,
    private val excluded: List<Tree>,
    val steps: List<SpotlessStep>,
    val unable: String?,
) {
    fun covers(relPath: String): Boolean =
        targets.any { it.covers(relPath) } && excluded.none { it.covers(relPath) }
}

/**
 * Spotless as a project's build runs it.
 *
 * @property lib the jars of Spotless itself that the build loaded, as Gradle fetched them
 */
internal class SpotlessWiring(
    val lib: List<String>,
    val formats: List<SpotlessFormat>
) {
    fun formats(relPath: String): List<SpotlessFormat> =
        formats.filter { it.covers(relPath) }
}

/**
 * A Spotless step as a build configured it, written by the sync in a form any checkout of the repository can read.
 *
 * @property local the files inside the checkout that the step names, relative to the checkout
 * @property fetched the files outside the checkout that the step names, which Gradle fetched
 */
internal class StepState(
    val bytes: ByteArray,
    val local: List<String>,
    val fetched: List<String>
)

/** One directory of the workspace the buf plugin makes of a project: [dir] relative to the checkout, under the [name] it gets there. */
internal class BufModule(
    val dir: String,
    val name: String,
    val linted: Boolean
)

/**
 * buf as a project's build runs it through the buf plugin.
 *
 * @property dir the project's directory, relative to the checkout
 * @property exe the buf executable, as Gradle fetched it
 * @property config the file that holds buf's configuration, relative to the checkout, or absolute when Gradle fetched it, or null
 * when the build leaves buf to its defaults
 * @property configHash names the content [config] had at the sync
 * @property formats whether the build has buf check how the files are formatted as well
 * @property workspaceFile whether the project's directory has a workspace file, which the plugin leaves buf to find
 * @property modules the directories of the workspace that the plugin makes when the project has the protobuf plugin. Empty without it.
 * @property workspace the `buf.yaml` the plugin writes for that workspace, or null without the protobuf plugin
 * @property unable why the sync could not read how the build runs buf, or null when it read it
 */
internal class BufWiring(
    val dir: String,
    val exe: String?,
    val config: String?,
    val configHash: String?,
    val formats: Boolean,
    val workspaceFile: Boolean,
    val modules: List<BufModule>,
    val workspace: String?,
    val unable: String?,
) {
    /** The directory the build lints that holds [relPath], when it is protobuf: a module with the protobuf plugin, else the project's. */
    fun holder(relPath: String): String? {
        if (!relPath.endsWith(PROTO)) {
            return null
        }
        val directories = if (workspace == null) listOf(dir) else modules.filter { it.linted }.map { it.dir }
        return directories.firstOrNull { it.isEmpty() || relPath.startsWith("$it/") }
    }
}

/**
 * How one Gradle project wires its static analysis, as the project reported it to a sync.
 *
 * @property build the directory of the project's build, relative to the checkout, and empty for the build at its root
 * @property dir the project's directory, relative to the checkout, and empty for a project at its root
 * @property scriptHash names the content its build script had when it reported
 * @property sets the source sets the project had when it reported, by the name of each directory under its `src`, or null when
 * it did not say. A build may give a project tasks for a source set only once it has one
 * @property offers the jars the project builds for the projects that compile against it, per variant, the usual variant first
 * @property classes where a JVM project compiles its main classes to
 * @property tasks the project's tasks that do nothing but run analyzers, each with the analyzers it runs
 * @property umbrellas the project's tasks that run analyzers among other work
 */
internal class ProjectWiring(
    val build: String,
    val path: String,
    val dir: String,
    val script: String?,
    val scriptHash: String,
    val sets: List<String>?,
    val synced: Instant,
    val included: List<String>,
    val detekt: DetektWiring?,
    val lint: LintWiring?,
    val spotless: SpotlessWiring?,
    val buf: BufWiring?,
    val offers: List<List<String>>,
    val classes: List<String>,
    val tasks: Map<String, Set<String>>,
    val umbrellas: Set<String>,
)

/** A tool version that the catalog at [catalog], relative to the checkout, pinned under [key] when the model was synced. */
internal class Follow(
    val tool: String,
    val version: String,
    val catalog: String,
    val key: String
)

/**
 * One build's projects as synced from one state of its build logic. A project is here once for each build script it was synced
 * with, the most recent first.
 *
 * @property states the Spotless steps the projects name, by id
 */
internal class BuildModel(
    val follows: List<Follow>,
    val states: Map<String, StepState>,
    entries: List<ProjectWiring>
) {
    private val byDir: Map<String, List<ProjectWiring>> = entries.sortedByDescending { it.synced }.groupBy { it.dir }
    val synced: Instant = entries.maxOfOrNull { it.synced } ?: Instant.EPOCH
    val included: List<String> = entries.firstOrNull { it.path == ":" }?.included.orEmpty()

    fun at(dir: String): List<ProjectWiring> =
        byDir[dir].orEmpty()

    /** Each project as last synced. */
    fun latest(): List<ProjectWiring> =
        byDir.values.map { it.first() }
}

/**
 * A worktree's static analysis wiring: for each of its builds, the model synced from build logic like the worktree's, or the
 * newest model while there is none. Files are named relative to the worktree.
 *
 * @property unsynced the builds, by directory, that have no model synced from build logic like the worktree's
 * @param scriptHash names the content a file of the worktree has now
 * @param modified when a file of the worktree was last written, which is the epoch for one that is missing
 */
internal class Wiring(
    val models: List<BuildModel>,
    val unsynced: List<String>,
    private val scriptHash: (String) -> String,
    private val modified: (String) -> Instant,
) {
    private val holders = Fresh<String, List<ProjectWiring>>(FRESH)

    private val projects by lazy { models.flatMap { it.latest() } }

    val tasks: TaskTable by lazy { TaskTable(projects, models.flatMap { it.states.values }) }

    /**
     * The detekt task that analyzes [relPath] with or without type resolution, and detekt as its project runs it: the nearest
     * project that has one.
     */
    fun detekt(relPath: String, typed: Boolean): Pair<DetektWiring, DetektTask>? =
        holding(relPath).firstNotNullOfOrNull { project -> project.detekt?.let { detekt -> detekt.task(relPath, typed)?.let { detekt to it } } }

    /** Spotless as the nearest project with a format that covers [relPath] runs it, and those formats. */
    fun spotless(relPath: String): Pair<SpotlessWiring, List<SpotlessFormat>>? =
        holding(relPath).firstNotNullOfOrNull { project ->
            project.spotless?.let { spotless -> spotless.formats(relPath).takeIf { it.isNotEmpty() }?.let { spotless to it } }
        }

    /** buf as the nearest project that lints [relPath] with it runs it, and the directory it lints that holds the file. */
    fun buf(relPath: String): Pair<BufWiring, String>? =
        holding(relPath).firstNotNullOfOrNull { project -> project.buf?.let { buf -> buf.holder(relPath)?.let { buf to it } } }

    /** The Spotless step a format names as [id]. */
    fun state(id: String): StepState? =
        models.firstNotNullOfOrNull { it.states[id] }

    /** The nearest synced project whose directory holds [relPath]. */
    fun owner(relPath: String): ProjectWiring? =
        holding(relPath).firstOrNull()

    /**
     * The builds that were not synced as the worktree is now, as far as analyzing [relPath] depends on them, each with the reason:
     * its build logic differs, the build script of the file's project changed, a build made the project's lint model from a
     * build script that has been written again since, the file is in a source set the project did not have, or the file's
     * module is no synced project and its build script or the build's settings script was written since the sync, which could
     * have made it one.
     *
     * @param nearest the closest directory above the file that has a build script
     */
    fun outdated(relPath: String, nearest: String?): List<Pair<String, String>> {
        val reasons = unsynced.filter {
            it.isEmpty() || relPath.startsWith("$it/")
        }.map { it to "its build logic has no synced model" }.toMutableList()
        val owner = owner(relPath) ?: return reasons
        if (owner.scriptHash != hashOf(owner)) {
            reasons += owner.build to "${owner.script ?: owner.dir} changed since it was synced"
        }
        if (owner.script != null && owner.lint != null) {
            val script = modified(owner.script)
            if (owner.lint.models.any { modified("$it/$MODEL_MARKER").let { written -> written > owner.synced && script > written } }) {
                reasons += owner.build to "${owner.script} was written again after a build made its lint model"
            }
        }
        val set = sourceSet(relPath, owner.dir)
        if (owner.sets != null && set != null && set !in owner.sets) {
            reasons += owner.build to "${owner.dir}/src/$set was added since it was synced"
        }
        if (nearest != null && nearest != owner.dir) {
            val decide = BUILD_SCRIPTS.map { "$nearest/$it" } + SETTINGS.map { inBuild(owner.build, it) }
            if (decide.any { modified(it) > owner.synced }) {
                reasons += owner.build to "$nearest is not synced"
            }
        }
        return reasons.distinctBy { it.first }
    }

    /** The project at [dir] as synced with the build script it has now, else as last synced. */
    fun at(dir: String): ProjectWiring? =
        models.firstNotNullOfOrNull { current(it, dir) }

    /** Every analyzer the projects' builds resolved jars for, each once for each version and set of jars. */
    fun tools(): List<ResolvedTool> =
        projects.flatMap { project ->
            val detekt = project.detekt
            listOfNotNull(
                detekt?.let { ResolvedTool(DETEKT, it.version, it.classpath, it.unable) },
                detekt?.pluginClasspath?.takeIf { it.isNotEmpty() }?.let { ResolvedTool(DETEKT_RULES, null, it, null) },
                project.lint?.let { ResolvedTool(LINT, it.runs, it.classpath, it.unable) },
            )
        }.distinct().sortedWith(compareBy({ it.name }, { it.version.orEmpty() }))

    /** Every rule jar the projects name that is built in the repository. A published one that Gradle fetched is not. */
    fun artifacts(): Set<String> =
        (
            projects.flatMap { it.detekt?.plugins.orEmpty() + it.lint?.checks.orEmpty() } +
                models.flatMap { it.states.values }.flatMap { it.local }
            )
            .filterTo(sortedSetOf()) { it.endsWith(".jar") && !it.startsWith('/') }

    private fun holding(relPath: String): List<ProjectWiring> =
        holders.get(relPath.substringBeforeLast('/', "")) { start ->
            generateSequence(start) {
                if (it.isEmpty()) null else it.substringBeforeLast('/', "")
            }.flatMap { dir -> models.asSequence().mapNotNull { current(it, dir) } }.toList()
        }

    private fun current(model: BuildModel, dir: String): ProjectWiring? {
        val synced = model.at(dir)
        if (synced.isEmpty()) {
            return null
        }
        return synced.firstOrNull { it.scriptHash == hashOf(it) } ?: synced.first()
    }

    private fun hashOf(project: ProjectWiring): String =
        project.script?.let(scriptHash) ?: NO_SCRIPT
}

internal const val NO_SCRIPT = "none"
internal val BUILD_SCRIPTS = listOf("build.gradle", "build.gradle.kts")
internal val SETTINGS = listOf("settings.gradle", "settings.gradle.kts")

/** The Gradle scripts in a project's directory that are the project's own, which lint reads when the project runs it. */
internal val PROJECT_SCRIPTS = BUILD_SCRIPTS + SETTINGS
internal const val SPOTLESS = "spotless"
internal const val DETEKT = "detekt"

/** What the jars of the rules a build adds to detekt are listed as. */
internal const val DETEKT_RULES = "detekt rules"

/** detekt with type resolution. */
internal const val DETEKT_TYPED = "detekt-tr"
internal const val LINT = "lint"
internal const val BUF = "buf"

/** The analyzers that compile a file against its module's classpath, and so read other files than the one they are given. */
internal val COMPILING = setOf(DETEKT_TYPED, LINT)
private const val PROTO = ".proto"

/** The files buf reads its settings from, in a module or above the modules of a workspace. */
internal val BUF_SETTINGS = listOf("buf.yaml", "buf.work.yaml", "buf.lock")

/** The source set of the project at [dir] that holds the file at [relPath]: the directory under the project's `src`, or null. */
private fun sourceSet(relPath: String, dir: String): String? =
    relPath.removePrefix(if (dir.isEmpty()) "" else "$dir/").split('/').takeIf { it.size > 2 && it.first() == "src" }?.get(1)

/** The file every lint model has, whose time is when a build wrote the model. */
internal const val MODEL_MARKER = "module.xml"

/** [path] of the build at [build], relative to the checkout as [build] is. */
internal fun inBuild(build: String, path: String): String =
    if (build.isEmpty()) path else "$build/$path"
