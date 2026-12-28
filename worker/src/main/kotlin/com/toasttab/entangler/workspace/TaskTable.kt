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

import com.toasttab.entangler.Roster
import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.StepState
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.isResource

/**
 * The Gradle tasks that do nothing but repeat analyzers, across a worktree's projects. A name that is such a task in one project
 * and an umbrella in another is left out. So is a project's task that an analyzer here cannot stand in for: detekt of a kind
 * whose tasks the project sets up differently from one another, and detekt with type resolution in a project without lint,
 * whose model is where a classpath comes from.
 *
 * @property covered each task's name with the analyzers it runs
 * @param states the Spotless steps the projects name
 */
internal class TaskTable(
    private val projects: Collection<ProjectWiring>,
    states: Collection<StepState>,
    private val roster: Roster,
) {
    val covered: Map<String, Set<String>>
    private val counts = mutableMapOf<String, Int>()
    private val reads: Map<String, List<Tree>>
    private val formatted: Collection<Tree>
    private val directories = projects.map { it.dir }

    init {
        val umbrellas = projects.flatMapTo(mutableSetOf()) { it.umbrellas }
        val analyzers = mutableMapOf<String, MutableSet<String>>()
        for (project in projects) {
            val unable =
                setOfNotNull(
                    DETEKT.takeIf { project.detekt?.alike(typed = false) == false },
                    DETEKT_TYPED.takeIf { project.detekt?.alike(typed = true) == false || project.lint == null },
                )
            for ((name, runs) in project.tasks) {
                if (name !in umbrellas && runs.none(unable::contains)) {
                    counts.merge(name, 1, Int::plus)
                    analyzers.getOrPut(name) { sortedSetOf() } += runs
                }
            }
        }
        covered = analyzers
        val everything = Patterns(emptyList(), emptyList())
        val files = mutableMapOf<String, MutableSet<String>>()

        fun note(analyzer: String, paths: List<String>) {
            files.getOrPut(analyzer) { sortedSetOf() } += paths
        }
        val unread = mutableMapOf<Pair<String, Patterns>, Tree>()
        val read = mutableMapOf<Pair<String, Patterns>, Tree>()
        val bufSettings = Patterns(BUF_SETTINGS.map { "**/$it" }, emptyList())
        val settings = mutableListOf<Tree>()
        for (project in projects) {
            project.detekt?.let { detekt ->
                for ((analyzer, tasks) in listOf(DETEKT to detekt.plain, DETEKT_TYPED to detekt.typed)) {
                    note(analyzer, tasks.flatMap { it.configs + listOfNotNull(it.baseline) } + detekt.plugins.mapNotNull(::sourceOf))
                }
            }
            project.lint?.let { note(LINT, listOfNotNull(it.config, it.baseline) + it.checks.mapNotNull(::sourceOf)) }
            for (format in project.spotless?.formats.orEmpty()) {
                format.targets.forEach { (if (format.unable != null) unread else read).putIfAbsent(it.path to it.patterns, it) }
            }
            project.buf?.let { buf ->
                settings += Tree(buf.dir, bufSettings)
                note(BUF, listOfNotNull(buf.config?.takeIf { !it.startsWith('/') }))
            }
        }
        note(SPOTLESS, states.flatMap { it.local }.map { sourceOf(it) ?: it })
        reads =
            files.mapValues { (analyzer, paths) ->
                paths.map { Tree(it, everything) } +
                    when (analyzer) {
                        SPOTLESS -> unread.values
                        BUF -> settings
                        else -> emptyList()
                    }
            }
        formatted = read.values
    }

    /** Up to four of each analyzer's task names, those found in the most projects, for telling an agent which tasks repeat the analyzers. */
    fun common(): List<String> =
        ANALYZERS.flatMap { analyzer ->
            val names = covered.filterValues { analyzer in it }.keys
            val most = names.maxOfOrNull(counts::getValue) ?: 0
            names.filter {
                counts.getValue(it) * 2 >= most
            }.sortedWith(compareBy({ -counts.getValue(it) }, { it.length }, { it })).take(COMMON_PER_ANALYZER)
        }.distinct()

    /**
     * The first of [files] that a task running [analyzers] reads and no analyzer here does: rule configuration, a baseline, the
     * source of a rule jar, a formatter step's settings file, what a format of the formatter that could not be read covers, a
     * file of a kind no look takes in that a format covers, buf's settings, and for lint the Java, manifest, Gradle and other
     * XML files it also checks and the resource files that are not XML. A project's own Gradle scripts are not among them:
     * lint is run here on those of a project that runs lint, and no lint task reads those of one that does not. Nor are the
     * XML resource files of a source set, which lint is run on here.
     */
    fun alsoReads(analyzers: Set<String>, files: List<String>): String? {
        val trees = analyzers.flatMap { reads[it].orEmpty() }
        val suffixes = if (LINT in analyzers) LINT_ALSO_READS else emptyList()
        val others = if (SPOTLESS in analyzers) formatted else emptyList()
        return files.firstOrNull { file ->
            (suffixes.any(file::endsWith) && file.substringAfterLast('/') !in PROJECT_SCRIPTS && !isResource(file)) ||
                (LINT in analyzers && isBinaryResource(file)) ||
                trees.any { it.covers(file) } ||
                (!isSource(file) && others.any { it.covers(file) })
        }
    }

    /** What the analyzers behind the tasks say they leave to them. */
    fun exceptions(): List<String> =
        covered.values.flatten().distinct().mapNotNull { roster.of(it)?.standIn?.exception }

    /**
     * The path of the first project whose task [name] a command runs [analyzer] by and that judges one of [files] from outside
     * it: a project whose task also judges the projects it depends on, as part of itself, by its own settings. The analyzer
     * here judges a file as its own project's task does. [asked] are the tasks the command names, with their project paths
     * where it gives them. A task named without one runs in every project.
     */
    fun judgedBeyond(analyzer: String, name: String, asked: Collection<String>, files: List<String>): String? =
        projects.firstOrNull { project ->
            roster.of(analyzer)?.standIn?.judgesDependencies(project) == true &&
                project.tasks[name].orEmpty().contains(analyzer) &&
                asked.any { it == name || ":${it.trimStart(':')}" == "${project.path.trimEnd(':')}:$name" } &&
                files.any { file -> directories.filter { it.isEmpty() || file.startsWith("$it/") }.maxByOrNull { it.length } != project.dir }
        }?.path

    /** The project directory a jar under a `build` directory is built from, or null for a coordinate. */
    private fun sourceOf(artifact: String): String? =
        artifact.takeIf { it.endsWith(".jar") && "/build/" in it }?.substringBefore("/build/")
}

private val ANALYZERS = listOf(SPOTLESS, DETEKT, DETEKT_TYPED, LINT, BUF)
private const val COMMON_PER_ANALYZER = 4

/** What Android lint checks besides Kotlin sources, which the lint analyzer here does not. */
private val LINT_ALSO_READS = listOf(".java", ".xml", ".toml", ".gradle", ".gradle.kts")
