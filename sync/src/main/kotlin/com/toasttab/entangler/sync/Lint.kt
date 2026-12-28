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

import groovy.lang.GroovySystem
import org.codehaus.groovy.ast.builder.AstBuilder
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import java.io.File
import java.net.URI

private const val LINT_TASKS = "com.android.build.gradle.internal.lint."
private val ANALYZING = setOf("AndroidLintTask", "AndroidLintTextOutputTask", "AndroidLintGlobalTask", "AndroidLintAnalysisTask")
private val REWRITING = listOf("lintFix", "updateLintBaseline")
private const val ANALYSIS = "lintAnalyze"

/** The lint tasks that hold the lint tool they run. */
private val RUNNING = listOf("AndroidLintAnalysisTask", "AndroidLintTask")

/** The configuration the Android Gradle plugin resolves lint through, by the name the plugin gives it. */
private const val LINT_TOOL = "androidLintTool"

/**
 * A project's Android lint.
 *
 * @property model what the model holds of it
 * @property usual the variants the project's `lint` task runs, which a build's own tasks and classpaths are preferred from
 * @property variants the variants the project analyzes with lint, as the names of the tasks that do have them
 */
internal class Lint(
    val model: Entry,
    val usual: List<String>,
    val variants: List<String>
) {
    /**
     * The variants each task that runs nothing but lint runs it for, by the task's name: those named in the lint tasks [graph]
     * says it leads to, and for the project's `lint` task the usual ones. A task that names none is left out.
     */
    fun followed(graph: TaskGraph): Map<String, List<String>> =
        graph.tasks.filterValues { it == listOf("lint") }.keys.associateWith { task ->
            graph.leaves(task).flatMap { leaf -> if (leaf == "lint") usual else variants.filter { leaf.contains(it) } }.distinct()
        }.filterValues { it.isNotEmpty() }
}

/** The project's Android lint, or null when the Android Gradle plugin registered no lint task. Notes the tasks that run lint. */
internal fun ProjectReader.lint(): Lint? {
    val lintTypes = types.filter { (name, type) -> type.startsWith(LINT_TASKS) && "Vital" !in name }
    for ((name, type) in lintTypes) {
        if (type.substringAfterLast('.') in ANALYZING && REWRITING.none(name::startsWith)) {
            analysis[name] = "lint"
        }
    }
    if (lintTypes.isEmpty()) {
        return null
    }
    val usual =
        if (lintTypes["lint"]?.endsWith(".AndroidLintGlobalTask") == true) {
            needs(task("lint")).names.map { it.removePrefix("lint") }.filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
    val models =
        lintTypes.mapNotNull { (name, type) ->
            try {
                when {
                    type.endsWith(".LintModelWriterTask") -> LintModel(usual, 0, name, directory(name, "outputDirectory"))
                    type.endsWith(".AndroidLintAnalysisTask") -> LintModel(usual, 1, name, directory(name, "lintModelDirectory"))
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }
    val variants = variants(usual)
    val kinds = kinds(variants)
    val dsl = dsl()
    val directories = models.sortedWith(compareBy({ it.unusual }, { it.kind }, { it.task })).map { it.directory }.distinct()
    val model =
        entry(
            "agp" to agp(lintTypes.keys.first()),
            "version" to project.providers.gradleProperty("android.experimental.lint.version").orNull,
            "checks" to declared(project.configurations.findByName("lintChecks")),
            "config" to setting(dsl, "lintConfig"),
            "baseline" to setting(dsl, "baseline"),
            "dependencies" to checksDependencies(dsl),
            "models" to directories,
            "libraries" to libraries(variants, kinds, directories),
            "apart" to apart(variants, lintTypes),
            "groovy" to GROOVY
        )
    try {
        model["classpath"] = tool(lintTypes).map(::rel)
    } catch (failure: Exception) {
        model["unable"] = unable(failure)
    }
    return Lint(
        model,
        usual,
        lintTypes.filterValues { it.endsWith(".AndroidLintAnalysisTask") }.keys.map { it.removePrefix(ANALYSIS) }.filter { it.isNotEmpty() }
    )
}

/**
 * The jars the Android Gradle plugin runs lint from: those the first task that runs lint holds as its lint tool's classpath,
 * and without such a task those of the configuration the plugin resolves lint through.
 */
private fun ProjectReader.tool(lintTypes: Map<String, String>): Set<File> {
    val running = lintTypes.filterValues { type -> RUNNING.any { type.endsWith(".$it") } }.keys.sorted()
    val held = running.firstNotNullOfOrNull { name -> task(name).readOrNull<Any>("lintTool")?.read<FileCollection>("classpath") }
    return (held ?: project.configurations.findByName(LINT_TOOL))?.files.orEmpty()
}

/**
 * Where a task writes or reads a lint model.
 *
 * @property unusual 1 unless the task is of a variant the project's `lint` task runs
 * @property kind 0 for the task that writes the model and 1 for one that reads it
 */
private class LintModel(
    usual: List<String>,
    val kind: Int,
    val task: String,
    val directory: String
) {
    val unusual = if (usual.any { task.lowercase().contains(it.lowercase()) }) 0 else 1
}

/** The variants whose configurations say what the project's sources compile against, the usual ones first. A JVM project has the one, unnamed. */
private fun ProjectReader.variants(usual: List<String>): List<String> =
    if (android() != null) usual.map { it.replaceFirstChar(Char::lowercase) } + "debug" else listOf("")

/**
 * The kinds of source set the project has besides its main and unit test sources: each name a variant has a compile classpath
 * for, such as `androidTest` for `debugAndroidTestCompileClasspath`, that starts the name of a directory under `src`.
 */
private fun ProjectReader.kinds(variants: List<String>): List<String> {
    val held = File(project.projectDir, "src").list().orEmpty()
    return project.configurations.names.flatMap { name ->
        variants.mapNotNull { variant ->
            name.takeIf { it.startsWith(variant) && it.endsWith(COMPILE_CLASSPATH) }
                ?.removePrefix(variant)?.removeSuffix(COMPILE_CLASSPATH)?.replaceFirstChar(Char::lowercase)
        }
    }.filter { kind -> kind.isNotEmpty() && kind != UNIT_TESTS && held.any { it.startsWith(kind) } }.distinct().sorted()
}

/**
 * What the project's sources compile against now, by kind of source set, where a lint model may not say. For `main` and
 * `test` that is when the build script was written after the lint models in [directories] were, or when none was written: a
 * model says nothing of a dependency added since. For each of the other [kinds] it is always. Null when there is nothing to
 * say. A library from a repository is its jars, and another project of the build is `project:<path>`, since what it offers
 * may not be built, and `fixtures:<path>` as well when the sources use its test fixtures. The lint checks an Android library ships are each `lint:<jar>`.
 */
private fun ProjectReader.libraries(variants: List<String>, kinds: List<String>, directories: List<String>): Entry? {
    val written = directories.maxOfOrNull { File(File(checkout, it), "module.xml").lastModified() } ?: 0
    val stale = written < project.buildFile.lastModified()
    if (!stale && kinds.isEmpty()) {
        return null
    }
    val android = android() != null

    fun jars(suffix: String): List<String> =
        variants.firstNotNullOfOrNull { project.configurations.findByName((it + suffix).replaceFirstChar(Char::lowercase)) }
            ?.let { configuration ->
                try {
                    fun artifacts(type: String): Set<File> =
                        configuration.incoming.artifactView { view ->
                            view.isLenient = true
                            view.componentFilter { it is ModuleComponentIdentifier }
                            view.attributes { it.attribute(ARTIFACT_TYPE, type) }
                        }.files.files

                    val projects =
                        configuration.incoming.resolutionResult.allComponents.mapNotNull { it.id as? ProjectComponentIdentifier }
                            .filter { it.build.buildPath == ":" && it.projectPath != project.path }
                            .map { "project:${it.projectPath}" }
                    val fixtures =
                        configuration.incoming.resolutionResult.allDependencies.filterIsInstance<ResolvedDependencyResult>()
                            .filter { dependency -> dependency.resolvedVariant.capabilities.any { it.name.endsWith(TEST_FIXTURES) } }
                            .mapNotNull { it.selected.id as? ProjectComponentIdentifier }
                            .filter { it.build.buildPath == ":" && it.projectPath != project.path }
                            .map { "$FIXTURES${it.projectPath}" }
                            .distinct()
                    val jars = artifacts(if (android) "android-classes-jar" else "jar").map { it.path }
                    val checks = if (android) artifacts("android-lint").map { "lint:${it.path}" } else emptyList()
                    projects + fixtures + jars + checks
                } catch (_: Exception) {
                    null
                }
            }
            .orEmpty()
    val reported = entry()
    if (stale) {
        reported["main"] = jars("CompileClasspath")
        reported["test"] = jars("UnitTestCompileClasspath").ifEmpty { jars("TestCompileClasspath") }
    }
    kinds.forEach { reported[it] = jars(it.replaceFirstChar(Char::uppercase) + "CompileClasspath") }
    return reported
}

/**
 * The differences between the compile classpaths of an Android project's variants, for the main sources as `main` and the unit
 * tests as `test`. `from` names the first of [variants] that has a compile classpath. Each other variant the project lints
 * lists what `from` compiles against and it does not as `lacks`, and the reverse as `has`. A library from a repository is
 * `library:<group>:<name>` and then its jars, and another project of the build is `project:<path>`.
 *
 * Only a variant whose classpath is declared otherwise than the first one's is resolved, and one that Gradle cannot resolve
 * whole is left out, as is one that compiles against the same. Null when nothing is left.
 */
private fun ProjectReader.apart(variants: List<String>, lintTypes: Map<String, String>): Entry? {
    if (android() == null) {
        return null
    }
    val configurations = project.configurations
    val from = variants.firstOrNull { configurations.findByName(it + COMPILE_CLASSPATH) != null } ?: return null
    val others =
        lintTypes.filter { (name, type) -> type.endsWith(".AndroidLintAnalysisTask") && lintTypes[name.replaceFirst(ANALYSIS, "lint")] != null }
            .keys.map { it.removePrefix(ANALYSIS) }
            .filter { it.isNotEmpty() && !it.equals(from, ignoreCase = true) }
            .sorted()
    val reported = entry("from" to from)
    for ((kind, suffix) in APART) {
        val usual = configurations.findByName(from + suffix) ?: continue
        val differing = entry()
        for (other in others) {
            val compiled = configurations.findByName(other.replaceFirstChar(Char::lowercase) + suffix) ?: continue
            if (declaredAlike(usual, compiled)) {
                continue
            }
            val difference =
                try {
                    difference(usual, compiled)
                } catch (_: Exception) {
                    null
                }
            if (difference != null) {
                differing[other] = difference
            }
        }
        if (differing.isNotEmpty()) {
            reported[kind] = differing
        }
    }
    return reported.takeIf { it.size > 1 }
}

/** Whether every configuration that declares a dependency for one of the two classpaths does so for the other. */
private fun declaredAlike(one: Configuration, other: Configuration): Boolean {
    val shared = one.hierarchy.intersect(other.hierarchy)
    return (one.hierarchy + other.hierarchy).none { it !in shared && it.dependencies.isNotEmpty() }
}

/** What [usual] resolves to and [other] does not, and the reverse, or null when either does not resolve whole or there is neither. */
private fun ProjectReader.difference(usual: Configuration, other: Configuration): Entry? {
    val mine = components(usual) ?: return null
    val theirs = components(other) ?: return null
    val lacks = only(usual, mine - theirs)
    val has = only(other, theirs - mine)
    return if (lacks.isEmpty() && has.isEmpty()) null else entry("lacks" to lacks, "has" to has)
}

/** The projects of the build and the libraries [configuration] resolves to, or null when it does not resolve all it declares. */
private fun ProjectReader.components(configuration: Configuration): Set<String>? {
    val resolved = configuration.incoming.resolutionResult
    if (resolved.allDependencies.any { it is UnresolvedDependencyResult }) {
        return null
    }
    return resolved.allComponents.mapNotNullTo(mutableSetOf()) { component ->
        when (val id = component.id) {
            is ProjectComponentIdentifier -> "$PROJECT${id.projectPath}".takeIf { id.build.buildPath == ":" && id.projectPath != project.path }
            is ModuleComponentIdentifier -> "$LIBRARY${id.group}:${id.module}"
            else -> null
        }
    }
}

/** Those of [components] as a difference names them, with the jars [configuration] has of the libraries among them. */
private fun only(configuration: Configuration, components: Set<String>): List<String> {
    if (components.isEmpty()) {
        return emptyList()
    }
    val jars =
        configuration.incoming.artifactView { view ->
            view.isLenient = true
            view.componentFilter { it is ModuleComponentIdentifier && "$LIBRARY${it.group}:${it.module}" in components }
            view.attributes { it.attribute(ARTIFACT_TYPE, ANDROID_CLASSES) }
        }.files.files
    return components.sorted() + jars.map { it.path }
}

private const val COMPILE_CLASSPATH = "CompileClasspath"
private const val PROJECT = "project:"
private const val FIXTURES = "fixtures:"
private const val TEST_FIXTURES = "-test-fixtures"
private const val LIBRARY = "library:"
private const val ANDROID_CLASSES = "android-classes-jar"

/** The compile classpaths that are told apart by variant, by the kind of source set, each as what follows the variant in its name. */
private val APART = mapOf("main" to COMPILE_CLASSPATH, "test" to "UnitTest$COMPILE_CLASSPATH")

/** A JVM project's unit tests, which every lint model covers as it covers the main sources. */
private const val UNIT_TESTS = "test"

private val ARTIFACT_TYPE = Attribute.of("artifactType", String::class.java)

/** The jars of the Groovy this Gradle runs on, which lint reads Groovy build scripts with when Gradle runs it. */
private val GROOVY: List<String> =
    listOf(GroovySystem::class.java, AstBuilder::class.java).mapNotNull { type ->
        val held = type.getResource("/${type.name.replace('.', '/')}.class")?.toString().orEmpty()
        held.takeIf { it.startsWith(IN_JAR) }?.substringBefore("!/")?.let { runCatching { File(URI(it.removePrefix("jar:"))).path }.getOrNull() }
    }.distinct()

private const val IN_JAR = "jar:file:"

private fun ProjectReader.directory(task: String, property: String): String =
    rel(task(task).read<Provider<FileSystemLocation>>(property).get().asFile)

/** The version of the Android Gradle plugin whose class loader loaded the type of [task], or null when it does not say. */
private fun ProjectReader.agp(task: String): String? =
    try {
        classes.getValue(task).classLoader.loadClass("com.android.Version").getField("ANDROID_GRADLE_PLUGIN_VERSION").get(null) as String?
    } catch (_: Exception) {
        null
    }

/** The build's lint settings: those of the `android` extension, or the `lint` extension of a project that is not an Android one. */
private fun ProjectReader.dsl(): Any? =
    android()?.readOrNull<Any>("lint") ?: project.extensions.findByName("lint")

/** The project's `android` extension, or null when it is not an Android project. */
private fun ProjectReader.android(): Any? =
    project.extensions.findByName("android")

/** Whether the build's lint settings have the project's lint also judge the projects it depends on, as part of itself. */
private fun checksDependencies(dsl: Any?): Boolean =
    try {
        dsl?.readOrNull<Boolean>("checkDependencies") == true
    } catch (_: Exception) {
        false
    }

private fun ProjectReader.setting(dsl: Any?, name: String): String? =
    try {
        dsl?.read<File?>(name)?.let(::rel)
    } catch (_: Exception) {
        null
    }
