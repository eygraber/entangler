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

import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.StepState
import com.toasttab.entangler.analyzer.api.Synced
import java.time.Instant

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
) : Synced {
    private val holders = Fresh<String, List<ProjectWiring>>(FRESH)

    private val projects by lazy { models.flatMap { it.latest() } }

    val tasks: TaskTable by lazy { TaskTable(projects, models.flatMap { it.states.values }) }

    override fun <T : Any> nearest(relPath: String, pick: (ProjectWiring) -> T?): T? =
        holding(relPath).firstNotNullOfOrNull(pick)

    override fun state(id: String): StepState? =
        models.firstNotNullOfOrNull { it.states[id] }

    override fun owner(relPath: String): ProjectWiring? =
        holding(relPath).firstOrNull()

    /**
     * The builds whose sync is out of date for analyzing [relPath], each with the reason: its build logic differs, the build
     * script of the file's project changed, the project's lint model was built from a build script written again since, the
     * file is in a source set the project did not have, or the file's module is not a synced project and its build script or
     * the build's settings script was written after the sync, which could have made it one.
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
        return synced.firstOrNull { it.scriptHash == hashOf(it) } ?: synced.firstOrNull()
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
