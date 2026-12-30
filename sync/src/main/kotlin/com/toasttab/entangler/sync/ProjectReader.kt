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
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.ServiceLoader

/** One JSON object of the model, with its keys in the order they were set. */
typealias Entry = MutableMap<String, Any?>

/** An [Entry] of [pairs]. */
fun entry(vararg pairs: Pair<String, Any?>): Entry =
    linkedMapOf(*pairs)

/**
 * What one project reported.
 *
 * @property project the project's part of the model, as JSON
 * @property shared what its sections share with other projects' sections, as JSON, by the section's id and then the id the
 * section names it by
 */
class Model(
    val project: String,
    val shared: Map<String, Map<String, String>>
)

/**
 * Reads how one project's build wires its static analysis from what its configured tasks, extensions and configurations hold.
 * Project sources are neither compiled nor run. Dependencies are resolved for the compile classpaths and for what the
 * analyzers' [SectionReader]s read.
 *
 * @property project the project that is read
 * @param root the checkout the build is in, which paths inside it are reported relative to
 */
class ProjectReader(
    val project: Project,
    val root: String
) {
    /** The checkout's directory, with links followed. */
    val checkout: String = File(root).canonicalPath

    /** Each task's type, by the task's name, without creating the task. */
    val classes: Map<String, Class<*>> = project.tasks.collectionSchema.elements.associate { it.name to it.publicType.concreteClass }

    /** The name of each task's type, by the task's name. */
    val types: Map<String, String> = classes.mapValues { it.value.name }

    /** The analyzer each task that only runs one analyzer runs, by the task's name. */
    val analysis: MutableMap<String, String> = linkedMapOf()

    /** What the names of the types of the tasks the analyzers' plugins register start with. */
    internal val owned: List<String> = READERS.flatMap { it.owns }

    /** What says what the project's sources compile against. */
    val compilation: Compilation by lazy { compilation() }

    /** What the project reports. */
    fun read(): Model {
        val sections = READERS.mapNotNull { reader -> reader.read(this)?.let { reader.id to it } }
        val graph = TaskGraph(this)
        val offers = offers(compilation.usual)
        val reported =
            entry(
                "path" to project.path,
                "dir" to rel(project.projectDir),
                "script" to project.buildFile.takeIf { it.exists() }?.let(::rel),
                "sets" to File(project.projectDir, "src").list().orEmpty().sorted(),
                "included" to if (project.path == ":") project.gradle.includedBuilds.map { rel(it.projectDir) } else emptyList(),
                "compile" to compilation.entry,
                "sections" to sections.associateTo(linkedMapOf()) { (id, section) -> id to section.entry(graph) },
                "offers" to offers,
                "classes" to classes(),
                "tasks" to graph.tasks,
                "umbrellas" to graph.umbrellas,
                "compiles" to types.keys.filter { name -> name.startsWith("compile") && COMPILERS.any(name::endsWith) }.sorted(),
                "generates" to classes.filterValues { type -> GENERATORS.any { implements(type, it) } }.keys.sorted(),
                "builders" to builders(offers.flatten().toSet())
            )
        val shared = sections.filter { it.second.shared.isNotEmpty() }.associate { (id, section) -> id to section.shared }
        return Model(JsonOutput.toJson(reported), shared)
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

    /** The task named [name], which is created when it has not been. */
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
                val byType =
                    (
                        elements.outgoing.artifacts +
                            elements.outgoing.variants.flatMap {
                                it.artifacts
                            }
                        )
                        .groupBy({ it.type }, { rel(it.file) })
                val android = byType["android-classes-jar"].orEmpty()
                elements.name to (if (android.isEmpty()) byType["jar"].orEmpty() else android + byType["r-class-jar"].orEmpty()).distinct()
            }
            .filter { (_, jars) -> jars.isNotEmpty() }
            .sortedWith(compareBy({ (name, _) -> if (usual.any { name.lowercase().startsWith(it.lowercase()) }) 0 else 1 }, { it.first }))
            .map { it.second }

    /**
     * The path of the task that builds each of the jars in [offered], which the project offers its dependents, by the jar. The
     * project's `Jar` tasks are created to see where each writes, and only when it offers something.
     */
    private fun builders(offered: Set<String>): Map<String, String> =
        classes
            .filterValues { offered.isNotEmpty() && implements(it, JAR_TASK) }
            .keys
            .mapNotNull { name ->
                try {
                    val jar = task(name) as AbstractArchiveTask
                    rel(jar.archiveFile.get().asFile).takeIf { it in offered }?.let { it to jar.path }
                } catch (_: Exception) {
                    null
                }
            }
            .toMap(sortedMapOf())

    private fun classes(): List<String> =
        try {
            (project.extensions.findByName("sourceSets") as? SourceSetContainer)
                ?.findByName("main")
                ?.output
                ?.classesDirs
                ?.files
                ?.map(::rel)
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
}

private const val UNABLE_LENGTH = 300

/** The analyzers' readers on the classpath this class was loaded from, in the order of their ids. */
private val READERS: List<SectionReader> =
    ServiceLoader.load(SectionReader::class.java, SectionReader::class.java.classLoader).sortedBy { it.id }

/** The SHA-256 of [bytes], in hexadecimal. */
fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** The type of a task that writes a jar. */
private const val JAR_TASK = "org.gradle.jvm.tasks.Jar"

/** What ends the name of a task that compiles a source set's Kotlin or Java. */
private val COMPILERS = listOf("Kotlin", "JavaWithJavac", "Java")

/**
 * The types of the tasks that generate a source set's sources by annotation processing: KSP's, as its Gradle plugin 2.3.14
 * registers it, and kapt's, which the Kotlin Gradle plugin 2.5.0 registers a subclass of.
 */
private val GENERATORS = listOf("com.google.devtools.ksp.gradle.KspAATask", "org.jetbrains.kotlin.gradle.internal.KaptTask")
