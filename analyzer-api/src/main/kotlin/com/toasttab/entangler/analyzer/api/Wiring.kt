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

package com.toasttab.entangler.analyzer.api

import java.time.Instant

/** Ant-style include and exclude patterns, as Gradle applies them to a path relative to a directory. No includes allows every path. */
class Patterns(
    includes: List<String>,
    excludes: List<String>
) {
    private val included = includes.map(::antRegex)
    private val excluded = excludes.map(::antRegex)

    /** Whether [path], relative to the directory, is included and not excluded. */
    fun allow(path: String): Boolean =
        (included.isEmpty() || included.any { it.matches(path) }) && excluded.none { it.matches(path) }
}

/** `**` stands for any number of directories, `*` and `?` stay inside one name, and a trailing `/` means everything below. */
fun antRegex(pattern: String): Regex {
    val parts = (if (pattern.endsWith('/')) "$pattern**" else pattern).split('/')
    return Regex(
        buildString {
            parts.forEachIndexed { index, part ->
                val last = index == parts.lastIndex
                if (part == "**") {
                    append(if (last) ".*" else "(?:[^/]+/)*")
                } else {
                    append(part.split('*').joinToString("[^/]*") { name -> name.split('?').joinToString("[^/]") { Regex.escape(it) } })
                    if (!last) {
                        append('/')
                    }
                }
            }
        }
    )
}

/** Files a Gradle task reads: the file at [path], or what is under the directory at [path] and passes [patterns]. */
class Tree(
    val path: String,
    val patterns: Patterns
) {
    /** [relPath] relative to this tree when the tree holds it, else null. */
    fun inside(relPath: String): String? {
        val inside =
            when {
                relPath == path -> return relPath.substringAfterLast('/')
                path.isEmpty() -> relPath
                relPath.startsWith(path) && relPath[path.length] == '/' -> relPath.substring(path.length + 1)
                else -> return null
            }
        return inside.takeIf(patterns::allow)
    }

    /** Whether this tree holds [relPath]. */
    fun covers(relPath: String): Boolean =
        inside(relPath) != null
}

/**
 * What one variant of a project compiles against otherwise than the usual one, as a sync resolved both. A library from a
 * repository is `library:<group>:<name>` and each of its jars' paths, and a project of the build is `project:<path>`.
 *
 * @property lacks what the usual variant compiles against and this one does not
 * @property has what this one compiles against and the usual variant does not
 */
class Apart(
    val lacks: List<String>,
    val has: List<String>
)

/**
 * Differences between the compile classpaths of a project’s variants.
 *
 * @property from the usual variant used for comparison, using the build’s configuration names
 * @property kinds for the main sources as `main` and the unit tests as `test`, each other variant that compiles against
 * something else than the usual one, by the variant's name
 */
class VariantsApart(
    val from: String,
    val kinds: Map<String, Map<String, Apart>>
) {
    /** The variants that compile against something else than the usual one. */
    val variants: List<String> = kinds.values.flatMap { it.keys }.distinct()
}

/**
 * Descriptions of a project’s compile classpaths.
 *
 * @property models where the project's build writes its lint models, relative to the checkout, the usual variant first
 * @property libraries what the project's sources compile against now where a lint model does not say, by kind of source set:
 * `main` and `test` when its build script was written after those models, and `androidTest` and `screenshotTest` when the
 * project has such sources. Each is a jar's path, or `project:<path>` for a project of the build
 * @property apart what tells the compile classpaths of the project's variants apart, or null when a sync found nothing that does
 * @property writers the names of the project's tasks that write a lint model, the usual variant's first, none when its sync
 * did not say
 * @property hostTests the host tests of a multiplatform project's Android target, or null for a project without them
 */
class CompileWiring(
    val models: List<String>,
    val libraries: Map<String, List<String>>,
    val apart: VariantsApart?,
    val writers: List<String>,
    val hostTests: HostTests?,
) {
    /**
     * The task that writes the lint model that covers [sources], a source set's directory relative to the project such as
     * `src/androidTest`, or null when the sync named none. The Android Gradle plugin 9.5.1 names the task of a variant's
     * main sources `generate<Variant>LintModel`, with `UnitTest`, `AndroidTest` or `TestFixtures` before `LintModel` for those
     * of its unit tests, its instrumented tests and its test fixtures. A source set of another kind of test has none.
     */
    fun writer(sources: String): String? {
        val set = sources.removePrefix("src/")
        val kind =
            when {
                set.startsWith("androidTest") -> "AndroidTest"
                set.startsWith("testFixtures") -> "TestFixtures"
                set.startsWith("test") -> "UnitTest"
                "Test" in set -> return null
                else -> ""
            }
        return writers.firstOrNull { task ->
            val named = task.removeSuffix(LINT_MODEL)
            named != task && named.endsWith(kind) && TESTS.none { it != kind && named.endsWith(it) }
        }
    }
}

private val TESTS = listOf("AndroidTest", "UnitTest", "TestFixtures")
private const val LINT_MODEL = "LintModel"

/**
 * The host tests of a multiplatform project's Android target. Directories are relative to the checkout.
 *
 * @property sources the source directories they are compiled from, those of the common tests among them
 * @property main the source directories of the main compilation they test
 * @property libraries what they compile against, as [CompileWiring.libraries] names it
 * @property classes the directories they are compiled to
 * @property task the name of the task that compiles them
 */
class HostTests(
    val sources: List<String>,
    val main: List<String>,
    val libraries: List<String>,
    val classes: List<String>,
    val task: String
)

/**
 * How one Gradle project wires its static analysis, as the project reported it to a sync.
 *
 * @property build the directory of the project's build, relative to the checkout, and empty for the build at its root
 * @property path the project's path in its build, such as `:app`
 * @property dir the project's directory, relative to the checkout, and empty for a project at its root
 * @property scriptHash names the content its build script had when it reported
 * @property sets the source sets the project had when it reported, by the name of each directory under its `src`, or null when
 * it did not say. A build may give a project tasks for a source set only once it has one
 * @property synced when the project reported
 * @property included the directories of the builds the project's build includes, relative to the checkout when inside it
 * @property compile where what its sources compile against is described, or null for a project the Android Gradle plugin
 * writes no lint model for
 * @property offers the jars the project builds for the projects that compile against it, per variant, the usual variant first
 * @property classes where a JVM project compiles its main classes to
 * @property tasks the project's tasks that do nothing but run analyzers, each with the analyzers it runs
 * @property umbrellas the project's tasks that run analyzers among other work
 * @property compiles the names of the project's tasks that compile a source set's Kotlin or Java, none when its sync did not say
 * @property generates the names of the project's tasks that generate a source set's sources by annotation processing, none
 * when its sync did not say
 * @property builders the path of the task that builds each jar the project offers, by the jar, none when its sync did not say
 */
class ProjectWiring(
    val build: String,
    val path: String,
    val dir: String,
    val script: String?,
    val scriptHash: String,
    val sets: List<String>?,
    val synced: Instant,
    val included: List<String>,
    val compile: CompileWiring?,
    private val sections: Map<String, Any>,
    val offers: List<List<String>>,
    val classes: List<String>,
    val tasks: Map<String, Set<String>>,
    val umbrellas: Set<String>,
    val compiles: List<String>,
    val generates: List<String>,
    val builders: Map<String, String> = emptyMap(),
) {
    /** What a sentence that names a task of the project says after it when its build is not the checkout's own. */
    val elsewhere: String = if (build.isEmpty()) "" else " in the build at $build"

    /** [task], a task of the project, as a sentence names it: by its path, with its build when that is not the checkout's own. */
    fun named(task: String): String =
        "${path.trimEnd(':')}:$task$elsewhere"

    /** The section parsed by the [SectionParser] with [id], or null when the project reported none. */
    fun section(id: String): Any? =
        sections[id]
}
