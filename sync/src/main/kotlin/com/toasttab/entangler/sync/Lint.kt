package com.toasttab.entangler.sync

import org.gradle.api.file.FileSystemLocation
import org.gradle.api.internal.provider.ProviderInternal
import org.gradle.api.provider.Provider
import java.io.File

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
    val dsl = dsl()
    return Lint(
        entry(
            "agp" to agp(lintTypes.keys.first()),
            "version" to project.providers.gradleProperty("android.experimental.lint.version").orNull,
            "checks" to declared(project.configurations.findByName("lintChecks")),
            "config" to setting(dsl, "lintConfig"),
            "baseline" to setting(dsl, "baseline"),
            "models" to models.sortedWith(compareBy({ it.unusual }, { it.kind }, { it.task })).map { it.directory }.distinct()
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

private fun ProjectReader.directory(task: String, property: String): String =
    rel(task(task).read<Provider<FileSystemLocation>>(property).get().asFile)

/** The version of the Android Gradle plugin whose class loader loaded the type of [task], or null when it does not say. */
private fun ProjectReader.agp(task: String): String? =
    try {
        val loader = (project.tasks.named(task) as ProviderInternal<*>).type!!.classLoader
        loader.loadClass("com.android.Version").getField("ANDROID_GRADLE_PLUGIN_VERSION").get(null) as String?
    } catch (_: Exception) {
        null
    }

/** The build's lint settings: those of the `android` extension, or the `lint` extension of a project that is not an Android one. */
private fun ProjectReader.dsl(): Any? {
    val android =
        try {
            project.extensions.findByName("android")?.read<Any?>("lint")
        } catch (_: Exception) {
            null
        }
    return android ?: project.extensions.findByName("lint")
}

private fun ProjectReader.setting(dsl: Any?, name: String): String? =
    try {
        dsl?.read<File?>(name)?.let(::rel)
    } catch (_: Exception) {
        null
    }
