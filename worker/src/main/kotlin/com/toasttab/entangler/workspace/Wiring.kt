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
import com.toasttab.entangler.Roster
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.ResolvedTool
import com.toasttab.entangler.analyzer.api.Synced
import java.time.Instant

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
 * @property shared what the projects' sections share, by the id of the section's reader and then by its own
 */
internal class BuildModel(
    val follows: List<Follow>,
    val shared: Map<String, Map<String, Any>>,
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
    private val roster: Roster,
    private val scriptHash: (String) -> String,
    private val modified: (String) -> Instant,
) : Synced {
    private val holders = Fresh<String, List<ProjectWiring>>(FRESH)

    private val projects by lazy { models.flatMap { it.latest() } }

    private val reported by lazy {
        Reported(projects, models.flatMap { it.shared.entries }.groupBy({ it.key }, { it.value.values }).mapValues { it.value.flatten() })
    }

    val tasks: TaskTable by lazy { TaskTable(reported, roster) }

    override fun <T : Any> nearest(relPath: String, pick: (ProjectWiring) -> T?): T? =
        holding(relPath).firstNotNullOfOrNull(pick)

    override fun shared(section: String, id: String): Any? =
        models.firstNotNullOfOrNull { it.shared[section]?.get(id) }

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
        val reasons =
            unsynced
                .filter {
                    it.isEmpty() || relPath.startsWith("$it/")
                }
                .map { it to NO_MODEL }
                .toMutableList()
        val owner = owner(relPath) ?: return reasons
        if (owner.scriptHash != hashOf(owner)) {
            reasons += owner.build to "${owner.script ?: owner.dir} changed since it was synced"
        }
        if (owner.script != null && owner.compile != null) {
            val script = modified(owner.script)
            if (owner.compile.models.any { modified("$it/$MODEL_MARKER").let { written -> written > owner.synced && script > written } }) {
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

    /** Every tool the projects' builds resolved jars for, each once for each version and set of jars. */
    fun tools(): List<ResolvedTool> =
        projects
            .flatMap { project -> roster.analyzers.flatMap { it.tooling.tools(project) } }
            .distinct()
            .sortedWith(compareBy({ it.name }, { it.version.orEmpty() }))

    /** Every rule jar the projects name that is built in the repository. A published one that Gradle fetched is not. */
    fun artifacts(): Set<String> =
        roster.analyzers.flatMap { it.tooling.artifacts(reported) }.filterTo(sortedSetOf()) { it.endsWith(".jar") && !it.startsWith('/') }

    private fun holding(relPath: String): List<ProjectWiring> =
        holders.get(relPath.substringBeforeLast('/', "")) { start ->
            generateSequence(start) { if (it.isEmpty()) null else it.substringBeforeLast('/', "") }
                .flatMap { dir -> models.asSequence().mapNotNull { current(it, dir) } }
                .toList()
        }

    private fun current(model: BuildModel, dir: String): ProjectWiring? {
        val synced = model.at(dir)
        return synced.firstOrNull { it.scriptHash == hashOf(it) } ?: synced.firstOrNull()
    }

    private fun hashOf(project: ProjectWiring): String =
        project.script?.let(scriptHash) ?: NO_SCRIPT
}

internal const val NO_SCRIPT = "none"

/** Why a build whose logic no stored model was synced from is out of date. */
internal const val NO_MODEL = "its build logic has no synced model"
internal val BUILD_SCRIPTS = listOf("build.gradle", "build.gradle.kts")
internal val SETTINGS = listOf("settings.gradle", "settings.gradle.kts")

/** The source set of the project at [dir] that holds the file at [relPath]: the directory under the project's `src`, or null. */
private fun sourceSet(relPath: String, dir: String): String? =
    relPath.removePrefix(if (dir.isEmpty()) "" else "$dir/").split('/').takeIf { it.size > 2 && it.first() == "src" }?.get(1)

/** The file every lint model has, whose time is when a build wrote the model. */
internal const val MODEL_MARKER = "module.xml"

/** [path] of the build at [build], relative to the checkout as [build] is. */
internal fun inBuild(build: String, path: String): String =
    if (build.isEmpty()) path else "$build/$path"
