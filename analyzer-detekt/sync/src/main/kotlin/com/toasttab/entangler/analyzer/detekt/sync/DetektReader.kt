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

package com.toasttab.entangler.analyzer.detekt.sync

import com.toasttab.entangler.sync.Entry
import com.toasttab.entangler.sync.ProjectReader
import com.toasttab.entangler.sync.Section
import com.toasttab.entangler.sync.SectionReader
import com.toasttab.entangler.sync.TaskGraph
import com.toasttab.entangler.sync.call
import com.toasttab.entangler.sync.entry
import com.toasttab.entangler.sync.field
import com.toasttab.entangler.sync.implements
import com.toasttab.entangler.sync.read
import com.toasttab.entangler.sync.readOrNull
import com.toasttab.entangler.sync.trees
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.util.PatternFilterable

private const val DETEKT_TASK = "dev.detekt.gradle.Detekt"
private const val KOTLIN_COMPILE = "org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile"
private val COMPILE_NAME = Regex("compile(.*)Kotlin(.*)")

/**
 * What the Android Gradle plugin 9.5.1 names the compile tasks of a Kotlin multiplatform project's Android target, such as
 * `compileAndroidMain`.
 */
private val MULTIPLATFORM_COMPILE_NAME = Regex("compileAndroid(.+)")
private const val SCRIPTING = "org.jetbrains.kotlin:kotlin-scripting-compiler-embeddable:"

/** Compiler plugin jars resolved so far, or resolution failures, keyed by their configurations’ declarations. */
private typealias PluginJars = MutableMap<List<List<String>>, Result<List<String>>>

/** Reads a project's detekt: its version, plugins, jars and tasks. */
class DetektReader : SectionReader {
    override val id: String = "detekt"
    override val owns: List<String> = listOf("dev.detekt.")

    /** Null when no detekt task of the project has sources. */
    override fun read(reader: ProjectReader): Section? {
        val tasks = reader.detektTasks(hashMapOf())
        tasks.forEach { reader.analysis[checkNotNull(it["name"]) as String] = if (it["typed"] == true) "detekt-tr" else "detekt" }
        if (tasks.isEmpty()) {
            return null
        }
        val detekt = reader.detekt(tasks)
        return object : Section {
            override fun entry(graph: TaskGraph): Entry {
                tasks.forEach { it["checked"] = it["name"] in graph.checked }
                return detekt
            }
        }
    }
}

/** Each detekt task with sources, including its inputs and settings. */
private fun ProjectReader.detektTasks(jars: PluginJars): List<Entry> =
    types
        .filterValues { it == DETEKT_TASK }
        .keys
        .map { name ->
            val detekt = task(name)
            val typed = detekt.read<ConfigurableFileCollection>("libraries").from.isNotEmpty()
            val compile = if (typed) compileTask(name) else null
            entry(
                "name" to name,
                "typed" to typed,
                "configs" to detekt.read<FileCollection>("config").files.map(::rel),
                "baseline" to detekt.read<Provider<FileSystemLocation>>("baseline").orNull?.asFile?.let(::rel),
                "buildUponDefaultConfig" to detekt.read<Provider<Boolean>>("buildUponDefaultConfig").getOrElse(false),
                "jvmTarget" to detekt.read<Provider<String>>("jvmTarget").orNull,
                "compiler" to if (typed) compiler(detekt, compile, jars) else null,
                "sources" to trees(detekt.field("sourceFiles")),
                "includes" to (detekt as PatternFilterable).includes.toList(),
                "excludes" to detekt.excludes.toList()
            )
        }
        .filter { (checkNotNull(it["sources"]) as List<*>).isNotEmpty() }

/**
 * What the Kotlin compiler is given for the sources [detekt] reads: the language and API versions, arguments, opt-ins and
 * explicit API mode the detekt plugin copies to its task from the Kotlin compile task of the same sources, and the compiler
 * plugins [compile], that task, loads, with their options as `plugin:<id>:<key>=<value>`. A path inside the checkout in an
 * option starts with [CHECKOUT]. Plugin jars Gradle cannot resolve are reported as `unable`.
 */
private fun ProjectReader.compiler(detekt: Task, compile: Task?, jars: PluginJars): Entry {
    val compiler =
        entry(
            "languageVersion" to detekt.readOrNull<Provider<String>>("languageVersion")?.orNull,
            "apiVersion" to detekt.readOrNull<Provider<String>>("apiVersion")?.orNull,
            "arguments" to detekt.readOrNull<Provider<List<String>>>("freeCompilerArgs")?.orNull.orEmpty(),
            "optIn" to detekt.readOrNull<Provider<List<String>>>("optIn")?.orNull.orEmpty(),
            "explicitApi" to detekt.readOrNull<Provider<String>>("explicitApi")?.orNull
        )
    if (compile == null) {
        return compiler
    }
    try {
        compiler["plugins"] = pluginJars(compile.read("pluginClasspath"), jars)
        compiler["pluginOptions"] =
            compile.read<Provider<List<Any>>>("pluginOptions").get().flatMap { config ->
                @Suppress("UNCHECKED_CAST")
                val options = checkNotNull(call(config.javaClass.getMethod("allOptions"), config)) as Map<String, List<Any>>
                options.flatMap { (plugin, set) ->
                    set.map { "plugin:$plugin:${it.read<String>("key")}=${it.read<String>("value").replace("$checkout/", CHECKOUT)}" }
                }
            }
    } catch (failure: Exception) {
        compiler["unable"] = unable(failure)
    }
    return compiler
}

/**
 * The jars [classpath] holds. Compile tasks of one project mostly take their plugins from configurations that declare the same
 * dependencies, which are resolved once, whether or not Gradle can. Nothing is resolved for configurations that declare only
 * the scripting plugin, which the Kotlin plugin gives every JVM compilation and which does nothing for a source file.
 */
private fun ProjectReader.pluginJars(classpath: ConfigurableFileCollection, jars: PluginJars): List<String> {
    val declared =
        classpath.from.map { held ->
            (held as? Configuration)
                ?.allDependencies
                ?.takeIf { all -> all.none { it is FileCollectionDependency } }
                ?.map { "${it.group}:${it.name}:${it.version}" }
        }
    if (declared.any { it == null }) {
        return classpath.files.map(::rel)
    }
    val known = declared.filterNotNull()
    if (known.flatten().all { it.startsWith(SCRIPTING) }) {
        return emptyList()
    }
    return jars.getOrPut(known) { runCatching { classpath.files.map(::rel) } }.getOrThrow()
}

/**
 * The Kotlin compile task for the sources the detekt task [name] reads, or null when there is none. The Kotlin plugin and the
 * detekt plugin name their tasks after the same compilation.
 */
private fun ProjectReader.compileTask(name: String): Task? {
    val compilation = name.removePrefix("detekt").lowercase()
    return classes.entries
        .firstOrNull { (task, type) ->
            val named =
                COMPILE_NAME.matchEntire(task)?.let { (it.groupValues[1] + it.groupValues[2]).lowercase() }
                    ?: MULTIPLATFORM_COMPILE_NAME.matchEntire(task)?.let { "${it.groupValues[1]}Android".lowercase() }
            named != null && (named == compilation || "main$named" == compilation) && implements(type, KOTLIN_COMPILE)
        }
        ?.let { task(it.key) }
}

/**
 * The project's detekt: the version, the plugins it declares and the jars it runs [tasks] with, which are those the first of
 * them resolves for detekt itself and for its plugins. Jars Gradle cannot resolve are reported as `unable`.
 */
private fun ProjectReader.detekt(tasks: List<Entry>): Entry {
    val detekt =
        entry(
            "version" to project.extensions.findByName("detekt")?.read<Provider<String>?>("toolVersion")?.orNull,
            "plugins" to declared(project.configurations.findByName("detektPlugins")),
            "tasks" to tasks
        )
    try {
        val first = task(checkNotNull(tasks.first()["name"]) as String)
        detekt["classpath"] = first.read<FileCollection>("detektClasspath").files.map(::rel)
        detekt["pluginClasspath"] = first.read<FileCollection>("pluginClasspath").files.map(::rel)
    } catch (failure: Exception) {
        detekt["unable"] = unable(failure)
    }
    return detekt
}

/** What stands for the checkout's directory, with the separator after it, at the start of a path in a compiler plugin's option. */
internal const val CHECKOUT = "<checkout>/"
