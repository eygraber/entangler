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
    private val reader: ProjectReader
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
        checked = mutableSetOf<String>().also { check("check", it) }
        val only = analysis.mapValuesTo(linkedMapOf()) { (_, analyzer) -> listOf(analyzer) }
        val among = mutableListOf<String>()
        for (name in edges.keys) {
            val reached = reach(name, mutableSetOf())
            if (reached.isNotEmpty() && only(name, mutableSetOf())) {
                only[name] = reached.sorted()
            } else if (reached.isNotEmpty()) {
                among += name
            }
        }
        tasks = only
        umbrellas = among
    }

    private fun reach(name: String, seen: MutableSet<String>): Set<String> {
        analysis[name]?.let { return setOf(it) }
        val edge = edges[name]
        if (!seen.add(name) || edge == null) {
            return emptySet()
        }
        return edge.names.flatMapTo(linkedSetOf()) { reach(it, seen) }
    }

    /** The tasks that run an analyzer themselves which [name] leads to, itself among them when it is one. */
    fun leaves(name: String): Set<String> =
        linkedSetOf<String>().also { leaves(name, mutableSetOf(), it) }

    private fun leaves(name: String, seen: MutableSet<String>, found: MutableSet<String>) {
        if (name in analysis) {
            found += name
        } else if (seen.add(name)) {
            edges[name]?.names?.forEach { leaves(it, seen, found) }
        }
    }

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

    private fun check(name: String, seen: MutableSet<String>) {
        if (seen.add(name)) {
            edges[name]?.names?.forEach { check(it, seen) }
        }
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
