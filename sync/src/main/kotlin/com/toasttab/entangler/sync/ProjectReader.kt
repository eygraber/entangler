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

import groovy.json.JsonOutput
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.tasks.SourceSetContainer
import java.io.File

/** One JSON object of the model, with its keys in the order they were set. */
internal typealias Entry = MutableMap<String, Any?>

internal fun entry(vararg pairs: Pair<String, Any?>): Entry =
    linkedMapOf(*pairs)

/**
 * What one project reported.
 *
 * @property project the project's part of the model, as JSON
 * @property states each Spotless step the project's formats name, as JSON, by the id the model names it by
 */
internal class Model(
    val project: String,
    val states: Map<String, String>
)

/**
 * Reads how one project's build wires its static analysis from what its configured tasks, extensions and configurations hold.
 * Project sources are neither compiled nor run. Dependencies are resolved for the analyzers' jars, rule jars, compiler plugins,
 * compile classpaths, the Spotless steps, which Spotless resolves as it does for its own tasks, and the buf plugin's executable
 * and configuration.
 *
 * @param root the checkout the build is in, which paths inside it are reported relative to
 */
internal class ProjectReader(
    val project: Project,
    val root: String
) {
    val checkout: String = File(root).canonicalPath

    /** Each task's type, by the task's name, without creating the task. */
    val classes: Map<String, Class<*>> = project.tasks.collectionSchema.elements.associate { it.name to it.publicType.concreteClass }

    /** The name of each task's type, by the task's name. */
    val types: Map<String, String> = classes.mapValues { it.value.name }

    /** The analyzer each task that only runs one analyzer runs, by the task's name. */
    val analysis = linkedMapOf<String, String>()

    /** The compiler plugin jars resolved so far, or why they could not be, by what the configurations they came from declare. */
    val pluginJars = hashMapOf<List<List<String>>, Result<List<String>>>()

    fun read(): Model {
        val detektTasks = detektTasks()
        detektTasks.forEach { analysis[it["name"] as String] = if (it["typed"] == true) "detekt-tr" else "detekt" }
        val lint = lint()
        val states = linkedMapOf<String, String>()
        val spotless = spotless(states)
        val buf = buf()
        val graph = TaskGraph(this)
        detektTasks.forEach { it["checked"] = it["name"] in graph.checked }
        lint?.let { it.model["variants"] = it.followed(graph) }
        val reported =
            entry(
                "path" to project.path,
                "dir" to rel(project.projectDir),
                "script" to project.buildFile.takeIf { it.exists() }?.let(::rel),
                "sets" to File(project.projectDir, "src").list().orEmpty().sorted(),
                "included" to if (project.path == ":") project.gradle.includedBuilds.map { rel(it.projectDir) } else emptyList(),
                "detekt" to detektTasks.takeIf { it.isNotEmpty() }?.let(::detekt),
                "lint" to lint?.model,
                "spotless" to spotless,
                "buf" to buf,
                "offers" to offers(lint?.usual.orEmpty()),
                "classes" to classes(),
                "tasks" to graph.tasks,
                "umbrellas" to graph.umbrellas
            )
        return Model(JsonOutput.toJson(reported), states)
    }

    /** [file]'s path inside the checkout, or its whole path outside it. */
    fun rel(file: File): String {
        val path = file.canonicalPath
        return when {
            path == checkout -> ""
            path.startsWith(checkout + File.separator) -> path.substring(checkout.length + 1)
            else -> path
        }
    }

    fun task(name: String): Task =
        project.tasks.named(name).get()

    /** What [configuration] declares, without resolving it: files as paths, projects as `project:<path>`, the rest as coordinates. */
    fun declared(configuration: Configuration?): List<String> =
        configuration?.dependencies.orEmpty().flatMap { dependency ->
            when (dependency) {
                is FileCollectionDependency -> dependency.files.files.map(::rel)
                is ProjectDependency -> listOf("project:${dependency.path}")
                else -> listOf("${dependency.group}:${dependency.name}:${dependency.version}")
            }
        }

    /** The first line of [failure], which a format or a plugin that cannot be read is reported with. */
    fun unable(failure: Exception): String {
        if (project.gradle.startParameter.isOffline) {
            throw failure
        }
        return failure.toString().lineSequence().first().take(UNABLE_LENGTH)
    }

    /**
     * The jars each configuration that offers the project's API to dependents holds, the configurations of the variants in
     * [usual] first.
     */
    private fun offers(usual: List<String>): List<List<String>> =
        project.configurations.names
            .filter { it == "apiElements" || it.endsWith("ApiElements") }
            .map(project.configurations::getByName)
            .filter { it.isCanBeConsumed && !it.isCanBeResolved && it.outgoing.capabilities.isEmpty() }
            .map { elements ->
                val byType = (
                    elements.outgoing.artifacts + elements.outgoing.variants.flatMap {
                        it.artifacts
                    }
                    ).groupBy({ it.type }, { rel(it.file) })
                val android = byType["android-classes-jar"].orEmpty()
                elements.name to (if (android.isEmpty()) byType["jar"].orEmpty() else android + byType["r-class-jar"].orEmpty()).distinct()
            }
            .filter { (_, jars) -> jars.isNotEmpty() }
            .sortedWith(compareBy({ (name, _) -> if (usual.any { name.lowercase().startsWith(it.lowercase()) }) 0 else 1 }, { it.first }))
            .map { it.second }

    private fun classes(): List<String> =
        try {
            (project.extensions.findByName("sourceSets") as? SourceSetContainer)?.findByName("main")?.output?.classesDirs?.files?.map(::rel)
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
}

private const val UNABLE_LENGTH = 300
