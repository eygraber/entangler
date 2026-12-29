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
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.Provider
import java.io.File

private const val LINT_TASKS = "com.android.build.gradle.internal.lint."
private const val ANALYSIS = "lintAnalyze"

/** The type the Android Gradle plugin gives the compilation of a multiplatform project's Android host tests. */
private const val HOST_TEST_COMPILATION = "com.android.build.api.dsl.KotlinMultiplatformAndroidHostTestCompilation"

/**
 * The lint models and compile classpaths that describe a project's compile dependencies. The Android Gradle plugin writes
 * the models; compile classpaths supply information the models may omit.
 *
 * @property tasks the type of each lint task the Android Gradle plugin registered in the project, by the task's name
 * @property usual the variants the project's `lint` task runs, whose tasks and classpaths take precedence
 * @property analyzed the variants the project analyzes with lint, as the names of the tasks that do have them
 * @property entry the model entry, or null when the plugin registered no lint task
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
            "apart" to apart(variants, lintTypes),
            "hostTests" to hostTests()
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
    /** 1 unless the task belongs to a variant the project's `lint` task runs. */
    val unusual = if (usual.any { task.lowercase().contains(it.lowercase()) }) 0 else 1
}

/**
 * The variants whose configurations declare compile dependencies, with the usual variants first. A JVM project has one
 * unnamed variant.
 */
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
            ?.let { compiledAgainst(it, android) }
            .orEmpty()
    val reported = entry()
    if (stale) {
        reported["main"] = jars("CompileClasspath")
        reported["test"] = jars("UnitTestCompileClasspath").ifEmpty { jars("TestCompileClasspath") }
    }
    kinds.forEach { reported[it] = jars(it.replaceFirstChar(Char::uppercase) + "CompileClasspath") }
    return reported
}

/** What [configuration] resolves to, as [libraries] reports it, or null when Gradle cannot resolve it. */
private fun ProjectReader.compiledAgainst(configuration: Configuration, android: Boolean): List<String>? =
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

/**
 * What the host tests of a multiplatform project's Android target are compiled from, against, by and to, or null when it has
 * none. The Kotlin plugin and the Android Gradle plugin declare each on the compilation. A project whose lint ignores test
 * sources has no lint model that covers them.
 */
private fun ProjectReader.hostTests(): Entry? {
    val targets = project.extensions.findByName("kotlin")?.readOrNull<Iterable<Any>>("targets") ?: return null
    val tests =
        targets
            .flatMap { it.read<Iterable<Any>>("compilations") }
            .firstOrNull { implements(it.javaClass, HOST_TEST_COMPILATION) }
            ?: return null
    return entry(
        "sources" to sources(listOf(tests)),
        "main" to sources(tests.read("associatedCompilations")),
        "libraries" to
            project.configurations
                .findByName(tests.read("compileDependencyConfigurationName"))
                ?.let { compiledAgainst(it, android = true) }
                .orEmpty(),
        "classes" to tests.read<Any>("output").read<FileCollection>("classesDirs").files.map(::rel),
        "task" to tests.read<Provider<Task>>("compileTaskProvider").get().name
    )
}

/** The Kotlin source directories of every source set of [compilations]. */
private fun ProjectReader.sources(compilations: Iterable<Any>): List<String> =
    compilations
        .flatMap { it.read<Iterable<Any>>("allKotlinSourceSets") }
        .flatMap { it.read<SourceDirectorySet>("kotlin").srcDirs }
        .map(::rel)
        .distinct()

/**
 * The differences between the compile classpaths of an Android project's variants, for the main sources as `main` and the unit
 * tests as `test`. `from` names the first of [variants] that has a compile classpath. Each other variant the project lints
 * lists what `from` compiles against and it does not as `lacks`, and the reverse as `has`. A library from a repository is
 * `library:<group>:<name>` and then its jars, and another project of the build is `project:<path>`.
 *
 * Only variants whose classpath declarations differ from the first variant's are resolved. Variants that Gradle cannot fully
 * resolve or that compile against the same dependencies are omitted. Null when none remain.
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

private fun declaredAlike(one: Configuration, other: Configuration): Boolean {
    val shared = one.hierarchy.intersect(other.hierarchy)
    return (one.hierarchy + other.hierarchy).none { it !in shared && it.dependencies.isNotEmpty() }
}

/** Classpath differences, or null if either classpath cannot fully resolve or both resolve to the same dependencies. */
private fun ProjectReader.difference(usual: Configuration, other: Configuration): Entry? {
    val mine = components(usual) ?: return null
    val theirs = components(other) ?: return null
    val lacks = only(usual, mine - theirs)
    val has = only(other, theirs - mine)
    return if (lacks.isEmpty() && has.isEmpty()) null else entry("lacks" to lacks, "has" to has)
}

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

/** Component identifiers and their library jars from [configuration]. */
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

private val APART = mapOf("main" to COMPILE_CLASSPATH, "test" to "UnitTest$COMPILE_CLASSPATH")

private const val UNIT_TESTS = "test"

private val ARTIFACT_TYPE = Attribute.of("artifactType", String::class.java)

private fun ProjectReader.directory(task: String, property: String): String =
    rel(task(task).read<Provider<FileSystemLocation>>(property).get().asFile)

/** The project's `android` extension, or null when it is not an Android project. */
fun ProjectReader.android(): Any? =
    project.extensions.findByName("android")
