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

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.TreeReport
import com.toasttab.entangler.analyzer.api.reported
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * One detekt task of a project. Paths are relative to the checkout.
 *
 * @property name the task's name
 * @property typed whether it runs with type resolution
 * @property checked whether the project's `check` task runs it
 * @property configs the configuration files the task reads
 * @property baseline the baseline the task leaves out the findings of, or null when it has none
 * @property buildUponDefaultConfig whether the task's configuration adds to detekt's own
 * @property jvmTarget the JVM the task resolves types for, or null for detekt's own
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
    /** Whether the task reads the file at [relPath]. */
    fun covers(relPath: String): Boolean =
        sources.any { tree -> tree.inside(relPath)?.let(patterns::allow) == true }

    /** Whether this task is set up as [other] is, whatever each reads. */
    fun configuredLike(other: DetektTask): Boolean =
        configs == other.configs && baseline == other.baseline && buildUponDefaultConfig == other.buildUponDefaultConfig
}

/**
 * What a Kotlin compile task gives the compiler beside its classpath and JVM target.
 *
 * @property languageVersion the Kotlin language version, or null for the compiler's own, as is [apiVersion]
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
 * @property version the version of detekt the build runs, or null when the sync found none
 * @property plugins rule jars built in the repository, as paths, and published ones, as coordinates
 * @property classpath the jars the build runs detekt from, as its Gradle resolved them: one built in the repository relative to
 * the checkout, and one Gradle fetched where its cache holds it
 * @property pluginClasspath the jars of the rules the build adds to detekt, resolved likewise
 * @property unable why Gradle could not resolve those jars, or null when it did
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

    /** The tasks without type resolution that `check` runs, or all of them when it runs none. */
    val plain: List<DetektTask> = untyped.filter { it.checked }.ifEmpty { untyped }

    /**
     * The tasks with type resolution that `check` runs, and those set up differently from every task without it, which is how a
     * build sets up one that it runs by name.
     */
    val typed: List<DetektTask> = tasks.filter { it.typed && (it.checked || untyped.none(it::configuredLike)) }.sortedBy { it.name }

    /** The first task of the kind [typed] names that reads the file at [relPath], or null when none does. */
    fun task(relPath: String, typed: Boolean): DetektTask? =
        tasks(typed).firstOrNull { it.covers(relPath) }

    /** Whether the tasks of a kind are all set up alike, so that the one a file is checked as stands for any that covers it. */
    fun alike(typed: Boolean): Boolean =
        tasks(typed).let { tasks -> tasks.all { it.configuredLike(tasks.first()) } }

    private fun tasks(typed: Boolean): List<DetektTask> =
        if (typed) this.typed else plain
}

/** The project's detekt as it reported it, or null for a project without detekt tasks. */
internal val ProjectWiring.detekt: DetektWiring?
    get() = section(DetektSections.id) as DetektWiring?

/** Reads the detekt a project reported. */
internal object DetektSections : SectionParser {
    override val id: String = "detekt"

    override fun project(section: JsonObject, sharing: Sharing): DetektWiring {
        val report = section.reported<DetektReport>()
        return DetektWiring(
            version = report.version,
            plugins = sharing.texts(report.plugins),
            classpath = sharing.jars(report.classpath),
            pluginClasspath = sharing.jars(report.pluginClasspath),
            unable = report.unable,
            tasks =
            report.tasks.map { task ->
                DetektTask(
                    name = sharing.text(task.name),
                    typed = task.typed,
                    checked = task.checked,
                    configs = sharing.texts(task.configs),
                    baseline = task.baseline?.let(sharing::text),
                    buildUponDefaultConfig = task.buildUponDefaultConfig,
                    jvmTarget = task.jvmTarget?.let(sharing::text),
                    compiler = task.compiler?.let { compiler(it, sharing) },
                    sources = sharing.trees(task.sources),
                    patterns = sharing.patterns(task.includes, task.excludes),
                )
            },
        )
    }

    /** One object for the tasks that report the same settings, which the tasks of a build mostly do. */
    private fun compiler(report: CompilerReport, sharing: Sharing): CompilerSettings {
        val optIn = report.optIn.takeIf { it.isNotEmpty() }?.let { listOf("-opt-in", it.joinToString(",")) }.orEmpty()
        val explicitApi = listOfNotNull(report.explicitApi?.let { "-Xexplicit-api=$it" })
        val settings =
            CompilerSettings(
                languageVersion = report.languageVersion,
                apiVersion = report.apiVersion,
                arguments = report.arguments + optIn + explicitApi,
                plugins = report.plugins,
                pluginOptions = report.pluginOptions,
                unable = report.unable,
            )
        return sharing.same(settings) { it.copy(plugins = sharing.jars(it.plugins)) }
    }
}

@Serializable
private class DetektReport @SkippedByGeneratedSerializer constructor() {
    val version: String? = null
    val plugins: List<String> = emptyList()
    val classpath: List<String> = emptyList()
    val pluginClasspath: List<String> = emptyList()
    val unable: String? = null
    val tasks: List<DetektTaskReport> = emptyList()
}

@Serializable
private class DetektTaskReport @SkippedByGeneratedSerializer constructor() {
    val name: String = ""
    val typed: Boolean = false
    val checked: Boolean = false
    val configs: List<String> = emptyList()
    val baseline: String? = null
    val buildUponDefaultConfig: Boolean = false
    val jvmTarget: String? = null
    val compiler: CompilerReport? = null
    val sources: List<TreeReport> = emptyList()
    val includes: List<String> = emptyList()
    val excludes: List<String> = emptyList()
}

@Serializable
private class CompilerReport @SkippedByGeneratedSerializer constructor() {
    val languageVersion: String? = null
    val apiVersion: String? = null
    val arguments: List<String> = emptyList()
    val plugins: List<String> = emptyList()
    val pluginOptions: List<String> = emptyList()
    val unable: String? = null
    val optIn: List<String> = emptyList()
    val explicitApi: String? = null
}
