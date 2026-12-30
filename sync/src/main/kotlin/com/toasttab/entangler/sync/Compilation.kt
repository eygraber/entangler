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

import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import java.io.File

private const val LINT_TASKS = "com.android.build.gradle.internal.lint."
private const val ANALYSIS = "lintAnalyze"

/**
 * What says what a project's sources compile against: the lint models the Android Gradle plugin writes for the project, and
 * its compile classpaths where a model may not say.
 *
 * @property tasks the type of each lint task the Android Gradle plugin registered in the project, by the task's name
 * @property usual the variants the project's `lint` task runs, which a build's own tasks and classpaths are preferred from
 * @property analyzed the variants the project analyzes with lint, as the names of the tasks that do have them
 * @property entry what the model holds of it, or null when the plugin registered no lint task
 */
class Compilation(
    val tasks: Map<String, String>,
    val usual: List<String>,
    val analyzed: List<String>,
    val entry: Entry?
)

internal fun ProjectReader.compilation(): Compilation {
    val lintTypes = types.filter { (name, type) -> type.startsWith(LINT_TASKS) && "Vital" !in name }
    if (lintTypes.isEmpty()) {
        return Compilation(lintTypes, emptyList(), emptyList(), null)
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
    val directories = models.sortedWith(compareBy({ it.unusual }, { it.kind }, { it.task })).map { it.directory }.distinct()
    return Compilation(
        lintTypes,
        usual,
        lintTypes.filterValues { it.endsWith(".AndroidLintAnalysisTask") }.keys.map { it.removePrefix(ANALYSIS) }.filter { it.isNotEmpty() },
        entry(
            "models" to directories,
            "writers" to models.filter { it.kind == 0 }.sortedWith(compareBy({ it.unusual }, { it.task })).map { it.task },
            "libraries" to libraries(variants, kinds(variants), directories),
            "apart" to apart(variants, lintTypes)
        )
    )
}

/**
 * Where a task writes or reads a lint model.
 *
 * @property kind 0 for the task that writes the model and 1 for one that reads it
 */
private class LintModel(
    usual: List<String>,
    val kind: Int,
    val task: String,
    val directory: String
) {
    /** 1 unless the task is of a variant the project's `lint` task runs. */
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
    return project.configurations.names
        .flatMap { name ->
            variants.mapNotNull { variant ->
                name
                    .takeIf { it.startsWith(variant) && it.endsWith(COMPILE_CLASSPATH) }
                    ?.removePrefix(variant)
                    ?.removeSuffix(COMPILE_CLASSPATH)
                    ?.replaceFirstChar(Char::lowercase)
            }
        }
        .filter { kind -> kind.isNotEmpty() && kind != UNIT_TESTS && held.any { it.startsWith(kind) } }
        .distinct()
        .sorted()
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
        variants
            .firstNotNullOfOrNull { project.configurations.findByName((it + suffix).replaceFirstChar(Char::lowercase)) }
            ?.let { configuration ->
                try {
                    fun artifacts(type: String): Set<File> =
                        configuration.incoming
                            .artifactView { view ->
                                view.isLenient = true
                                view.componentFilter { it is ModuleComponentIdentifier }
                                view.attributes { it.attribute(ARTIFACT_TYPE, type) }
                            }
                            .files
                            .files

                    val projects =
                        configuration.incoming.resolutionResult.allComponents
                            .mapNotNull { it.id as? ProjectComponentIdentifier }
                            .filter { it.build.buildPath == ":" && it.projectPath != project.path }
                            .map { "project:${it.projectPath}" }
                    val fixtures =
                        configuration.incoming.resolutionResult.allDependencies
                            .filterIsInstance<ResolvedDependencyResult>()
                            .filter { dependency -> dependency.resolvedVariant.capabilities.any { it.name.endsWith(TEST_FIXTURES) } }
                            .mapNotNull { it.selected.id as? ProjectComponentIdentifier }
                            .filter { it.build.buildPath == ":" }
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
        lintTypes
            .filter { (name, type) -> type.endsWith(".AndroidLintAnalysisTask") && lintTypes[name.replaceFirst(ANALYSIS, "lint")] != null }
            .keys
            .map { it.removePrefix(ANALYSIS) }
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
        configuration.incoming
            .artifactView { view ->
                view.isLenient = true
                view.componentFilter { it is ModuleComponentIdentifier && "$LIBRARY${it.group}:${it.module}" in components }
                view.attributes { it.attribute(ARTIFACT_TYPE, ANDROID_CLASSES) }
            }
            .files
            .files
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

private fun ProjectReader.directory(task: String, property: String): String =
    rel(task(task).read<Provider<FileSystemLocation>>(property).get().asFile)

/** The project's `android` extension, or null when it is not an Android project. */
fun ProjectReader.android(): Any? =
    project.extensions.findByName("android")
