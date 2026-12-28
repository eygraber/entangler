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
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.Unread

/**
 * The Gradle tasks that do nothing but repeat analyzers, across a worktree's projects. A name that is such a task in one project
 * and an umbrella in another is left out. So is a project's task that runs an analyzer that says it cannot stand in for its
 * tasks there.
 *
 * @property covered each task's name with the analyzers it runs
 */
internal class TaskTable(
    reported: Reported,
    private val roster: Roster,
) {
    val covered: Map<String, Set<String>>
    private val projects = reported.projects
    private val counts = mutableMapOf<String, Int>()
    private val unread: Map<String, Unread> by lazy { roster.analyzers.associate { it.id to it.standIn.unread(reported) } }
    private val directories = projects.map { it.dir }

    init {
        val umbrellas = projects.flatMapTo(mutableSetOf()) { it.umbrellas }
        val analyzers = mutableMapOf<String, MutableSet<String>>()
        for (project in projects) {
            for ((name, runs) in project.tasks) {
                if (name !in umbrellas && runs.all { roster.of(it)?.standIn?.able(project) == true }) {
                    counts.merge(name, 1, Int::plus)
                    analyzers.getOrPut(name) { sortedSetOf() } += runs
                }
            }
        }
        covered = analyzers
    }

    /** Up to four of each analyzer's task names, those found in the most projects, for telling an agent which tasks repeat the analyzers. */
    fun common(): List<String> =
        roster.analyzers
            .sortedBy { it.rank }
            .flatMap { analyzer ->
                val names = covered.filterValues { analyzer.id in it }.keys
                val most = names.maxOfOrNull(counts::getValue) ?: 0
                names
                    .filter {
                        counts.getValue(it) * 2 >= most
                    }
                    .sortedWith(compareBy({ -counts.getValue(it) }, { it.length }, { it }))
                    .take(COMMON_PER_ANALYZER)
            }
            .distinct()

    /**
     * The first of [files] that a task running [analyzers] reads and no analyzer here does, by what each of them says its
     * tasks read: rule configuration, a baseline, the source of a rule jar, a settings file, a file of a kind its tasks check
     * and it does not, and in a tree it reads only the source files of, a file of a kind no look takes in.
     */
    fun alsoReads(analyzers: Set<String>, files: List<String>): String? {
        val told = analyzers.mapNotNull(unread::get)
        return files.firstOrNull { file ->
            told.any {
                it.kind(file) ||
                    it.trees.any { tree -> tree.covers(file) } ||
                    (!isSource(file) && it.unseen.any { tree -> tree.covers(file) })
            }
        }
    }

    /** What the analyzers behind the tasks say they report besides what the tasks' names say. */
    fun also(): List<String> =
        covered.values.flatten().distinct().mapNotNull { roster.of(it)?.standIn?.also }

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
        projects
            .firstOrNull { project ->
                roster.of(analyzer)?.standIn?.judgesDependencies(project) == true &&
                    project.tasks[name].orEmpty().contains(analyzer) &&
                    asked.any { it == name || ":${it.trimStart(':')}" == "${project.path.trimEnd(':')}:$name" } &&
                    files.any { file -> directories.filter { it.isEmpty() || file.startsWith("$it/") }.maxByOrNull { it.length } != project.dir }
            }
            ?.path
}

private const val COMMON_PER_ANALYZER = 4
