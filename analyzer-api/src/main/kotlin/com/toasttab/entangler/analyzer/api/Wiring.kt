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

import java.time.Instant

/** Ant-style include and exclude patterns, as Gradle applies them to a path relative to a directory. No includes allows every path. */
class Patterns(
    includes: List<String>,
    excludes: List<String>
) {
    private val included = includes.map(::antRegex)
    private val excluded = excludes.map(::antRegex)

    fun allow(path: String): Boolean =
        (included.isEmpty() || included.any { it.matches(path) }) && excluded.none { it.matches(path) }
}

/** `**` stands for any number of directories, `*` and `?` stay inside one name, and a trailing `/` means everything below. */
fun antRegex(pattern: String): Regex {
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
class Tree(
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
class DetektTask(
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
data class CompilerSettings(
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
class DetektWiring(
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
class Apart(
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
class VariantsApart(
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
class LintWiring(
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
)

/** One step of a Spotless format, with the id its state has in the build's model. */
class SpotlessStep(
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
class SpotlessFormat(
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
class SpotlessWiring(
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
class StepState(
    val bytes: ByteArray,
    val local: List<String>,
    val fetched: List<String>
)

/** One directory of the workspace the buf plugin makes of a project: [dir] relative to the checkout, under the [name] it gets there. */
class BufModule(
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
class BufWiring(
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
class ProjectWiring(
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

private const val PROTO = ".proto"
