package com.toasttab.entangler.sync

import groovy.lang.GroovySystem
import org.codehaus.groovy.ast.builder.AstBuilder
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import java.io.File
import java.net.URI

private const val LINT_TASKS = "com.android.build.gradle.internal.lint."
private val ANALYZING = setOf("AndroidLintTask", "AndroidLintTextOutputTask", "AndroidLintGlobalTask", "AndroidLintAnalysisTask")
private val REWRITING = listOf("lintFix", "updateLintBaseline")

/**
 * A project's Android lint.
 *
 * @property model what the model holds of it
 * @property usual the variants the project's `lint` task runs, which a build's own tasks and classpaths are preferred from
 */
internal class Lint(
    val model: Entry,
    val usual: List<String>
)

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
    val held = File(project.projectDir, "src").list().orEmpty()
    val unread = UNMODELED.filter { kind -> held.any { it.startsWith(kind) } && lintTypes.keys.none { it.contains(kind, ignoreCase = true) } }
    val dsl = dsl()
    val directories = models.sortedWith(compareBy({ it.unusual }, { it.kind }, { it.task })).map { it.directory }.distinct()
    return Lint(
        entry(
            "agp" to agp(lintTypes.keys.first()),
            "version" to project.providers.gradleProperty("android.experimental.lint.version").orNull,
            "checks" to declared(project.configurations.findByName("lintChecks")),
            "config" to setting(dsl, "lintConfig"),
            "baseline" to setting(dsl, "baseline"),
            "models" to directories,
            "libraries" to libraries(usual, directories),
            "unread" to unread,
            "groovy" to GROOVY
        ),
        usual
    )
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

/**
 * What the project's sources compile against now, by kind of source set, where a lint model does not say. For `main` and
 * `test` that is when the build script was written after the lint models in [directories] were, or when none was written: a
 * model says nothing of a dependency added since. For the source sets no lint model is written for, [UNMODELED], it is whenever
 * the project has such a directory. Null when there is nothing to say. A library from a repository is its jars, and another
 * project of the build is `project:<path>`, since what it offers may not be built. The lint checks an Android library ships
 * are each `lint:<jar>`.
 */
private fun ProjectReader.libraries(usual: List<String>, directories: List<String>): Entry? {
    val written = directories.maxOfOrNull { File(File(checkout, it), "module.xml").lastModified() } ?: 0
    val stale = written < project.buildFile.lastModified()
    val held = File(project.projectDir, "src").list().orEmpty()
    val kinds = UNMODELED.filter { kind -> held.any { it.startsWith(kind) } }
    if (!stale && kinds.isEmpty()) {
        return null
    }
    val android = project.extensions.findByName("android") != null
    val variants = if (android) usual.map { it.replaceFirstChar(Char::lowercase) } + "debug" else listOf("")
    val type = if (android) "android-classes-jar" else "jar"

    fun jars(suffix: String): List<String> =
        variants.firstNotNullOfOrNull { project.configurations.findByName((it + suffix).replaceFirstChar(Char::lowercase)) }
            ?.let { configuration ->
                try {
                    val projects =
                        configuration.incoming.resolutionResult.allComponents.mapNotNull { it.id as? ProjectComponentIdentifier }
                            .filter { it.build.buildPath == ":" && it.projectPath != project.path }
                            .map { "project:${it.projectPath}" }
                    val jars =
                        configuration.incoming.artifactView { view ->
                            view.isLenient = true
                            view.componentFilter { it is ModuleComponentIdentifier }
                            view.attributes { it.attribute(ARTIFACT_TYPE, type) }
                        }.files.files.map { it.path }
                    val checks =
                        if (android) {
                            configuration.incoming.artifactView { view ->
                                view.isLenient = true
                                view.componentFilter { it is ModuleComponentIdentifier }
                                view.attributes { it.attribute(ARTIFACT_TYPE, "android-lint") }
                            }.files.files.map { "lint:${it.path}" }
                        } else {
                            emptyList()
                        }
                    projects + jars + checks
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

/** Source sets of an Android project that the Android Gradle plugin writes no lint model for, by the start of their directory's name. */
private val UNMODELED = listOf("androidTest", "screenshotTest")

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
    project.extensions.findByName("android")?.readOrNull<Any>("lint") ?: project.extensions.findByName("lint")

private fun ProjectReader.setting(dsl: Any?, name: String): String? =
    try {
        dsl?.read<File?>(name)?.let(::rel)
    } catch (_: Exception) {
        null
    }
