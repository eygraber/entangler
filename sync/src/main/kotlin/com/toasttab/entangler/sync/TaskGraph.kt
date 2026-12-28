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

package com.toasttab.entangler.sync

import org.gradle.api.Task
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskCollection
import org.gradle.api.tasks.TaskProvider

/**
 * The tasks of this project that a task depends on, as far as its declared dependencies name them.
 *
 * @property names the tasks of this project among them
 * @property opaque whether running the task does more than run those: a dependency is a task of another project or names no
 * task, or, in a [TaskGraph], the task has work of its own
 */
internal class Needs(
    val names: List<String>,
    val opaque: Boolean
)

internal fun ProjectReader.needs(owner: Task): Needs {
    val wanted = mutableListOf<String>()
    var opaque = false

    fun flat(value: Any?) {
        when (value) {
            is CharSequence -> wanted += value.toString()

            is Task -> wanted += value.path

            is TaskProvider<*> -> wanted += value.name

            is TaskCollection<*> -> wanted += value.names

            is Provider<*> ->
                try {
                    flat(value.get())
                } catch (_: Exception) {
                    opaque = true
                }

            is Iterable<*> -> value.forEach(::flat)

            else -> opaque = true
        }
    }

    owner.dependsOn.forEach(::flat)
    val named = wanted.map(::local)
    return Needs(named.filterNotNull().distinct(), opaque || named.any { it == null })
}

/** The name of the task of this project that [reference] names, or null when it names a task of another project. */
private fun ProjectReader.local(reference: String): String? {
    if (':' !in reference) {
        return reference
    }
    val owner = if (project.path == ":") "" else project.path
    return reference.substringAfterLast(':').takeIf { reference.substringBeforeLast(':') == owner }
}

/**
 * Which tasks lead to the analyzers, from the dependencies the project's lifecycle tasks declare. Tasks of the plugins that do
 * the build's real work are not looked at, so they are not created.
 *
 * @property tasks the analyzers each task runs, for the tasks that run analyzers and nothing else
 * @property umbrellas the tasks that run analyzers among other work
 * @property checked the tasks `check` depends on, directly or through other tasks
 */
internal class TaskGraph(
    reader: ProjectReader
) {
    private val analysis = reader.analysis
    private val edges = linkedMapOf<String, Needs>()

    val tasks: Map<String, List<String>>
    val umbrellas: List<String>
    val checked: Set<String>

    init {
        for ((name, type) in reader.types) {
            if (name in analysis || name == TASK || HEAVY.any(type::startsWith)) {
                continue
            }
            try {
                val realized = reader.task(name)
                val needed = reader.needs(realized)
                edges[name] = Needs(needed.names, needed.opaque || realized.actions.isNotEmpty())
            } catch (_: Exception) {
            }
        }
        checked = reachable("check")
        val only = analysis.mapValuesTo(linkedMapOf()) { (_, analyzer) -> listOf(analyzer) }
        val among = mutableListOf<String>()
        for (name in edges.keys) {
            val reached = leaves(name).map(analysis::getValue).distinct()
            if (reached.isNotEmpty() && only(name, mutableSetOf())) {
                only[name] = reached.sorted()
            } else if (reached.isNotEmpty()) {
                among += name
            }
        }
        tasks = only
        umbrellas = among
    }

    /** The tasks [name] leads to, itself first and the rest in the order they are reached. */
    private fun reachable(name: String, seen: MutableSet<String> = linkedSetOf()): Set<String> {
        if (seen.add(name)) {
            edges[name]?.names?.forEach { reachable(it, seen) }
        }
        return seen
    }

    /** The tasks that run an analyzer themselves which [name] leads to, itself among them when it is one. */
    fun leaves(name: String): Set<String> =
        reachable(name).filterTo(linkedSetOf()) { it in analysis }

    /** Whether [name] runs analyzers and nothing else. [following] holds the tasks that led here, which a cycle leads back to. */
    private fun only(name: String, following: MutableSet<String>): Boolean {
        if (name in analysis) {
            return true
        }
        val edge = edges[name]
        if (edge == null || edge.opaque || edge.names.isEmpty() || !following.add(name)) {
            return false
        }
        return edge.names.all { only(it, following) }.also { following.remove(name) }
    }
}

private val HEAVY =
    listOf(
        "com.android.",
        "org.jetbrains.kotlin.",
        "com.google.devtools.ksp.",
        "com.diffplug.",
        "dev.detekt.",
        "org.gradle.api.tasks.",
        "org.gradle.jvm.",
        "org.gradle.language.",
        "org.gradle.testing.",
        "org.gradle.api.plugins.",
        "org.gradle.api.publish.",
        "org.gradle.api.reporting.",
        "org.gradle.buildinit.",
        "org.gradle.configuration.",
        "org.gradle.api.internal."
    )
