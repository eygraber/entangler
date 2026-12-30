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

import java.nio.file.Path

/**
 * What lint needs to know from an Android module's manifest.
 *
 * @property packageName the package the module's code is in, as the lint model names it
 * @property minSdk the lowest Android API level the module runs on, as the lint model names it
 * @property targetSdk the Android API level the module targets, as the lint model names it
 * @property merged where the build that wrote the lint model merges the module's manifests to, whether or not it has
 * @property root the checkout that build ran in
 * @property sources the manifests the build merges for the module's main sources, relative to the module, whether or not they exist
 */
class ManifestFacts(
    val packageName: String,
    val minSdk: String,
    val targetSdk: String,
    val merged: Path?,
    val root: Path,
    val sources: List<String>,
)

/**
 * Lint settings as the build wrote them into the module's lint model.
 *
 * @property disabled the ids of the checks the build turns off
 * @property warningsAsErrors whether the build has lint report its warnings as errors
 * @property checkTestSources whether the build has lint run all its checks on test sources
 * @property severities the severity the build gives a check, by the check's id
 * @property ignoreTestSources whether the build has lint leave test sources alone
 * @property ignoreTestFixtures whether the build has lint leave test fixtures alone
 */
class LintOptions(
    val disabled: List<String>,
    val warningsAsErrors: Boolean,
    val checkTestSources: Boolean,
    val severities: Map<String, String>,
    val ignoreTestSources: Boolean,
    val ignoreTestFixtures: Boolean,
)

/** The source set’s kind of sources, using lint’s names. */
enum class SourceKind {
    /** The module's main sources. */
    MAIN,

    /** Tests that run on the machine that builds them. */
    UNIT_TESTS,

    /** Tests that run on a device. */
    INSTRUMENTATION_TESTS,

    /** Tests the lint model names without saying which of the two they are. */
    UNKNOWN_TEST,

    /** Sources the module's tests and other modules' tests share. */
    TEST_FIXTURES;

    /** Whether lint runs only its checks for tests on these, unless the build has it check test sources. */
    val tests: Boolean
        get() = this == UNIT_TESTS || this == INSTRUMENTATION_TESTS || this == UNKNOWN_TEST
}

/**
 * What the Gradle lint task gives lint for a source set besides its classpath, as the lint model names it.
 *
 * @property kind what kind of sources lint takes them for
 * @property resources the resource directories of the module's main sources, which lint looks resources up in
 * @property annotations the annotation archives of the Android libraries on the classpath
 * @property desugaring what the build desugars, in the words of a lint project, or null for lint's default
 * @property backported the files that list what the build desugars, when it desugars the core library
 * @property tests the module's test and test-fixture source directories
 * @property withheld the classpath entries the lint task leaves out for the source set: the module's resource classes, and
 * what its build makes of its main classes for the modules that depend on it when the classes themselves are there. None
 * when the lint model gives the source set those resource classes, among its own class outputs or in the library it names
 * for the module itself
 */
class SourceFacts(
    val kind: SourceKind,
    val resources: List<Path>,
    val annotations: List<Path>,
    val desugaring: String?,
    val backported: List<Path>,
    val tests: TestFolders,
    val withheld: List<Path>,
)

/**
 * The source directories the lint model lists for a module's tests and test fixtures, whether or not they exist.
 *
 * @property unit those of unit tests
 * @property instrumented those of instrumented tests
 * @property fixtures those of test fixtures
 */
class TestFolders(
    val unit: List<Path>,
    val instrumented: List<Path>,
    val fixtures: List<Path>,
) {
    companion object {
        /** No unit-test, instrumented-test or test-fixture directories. */
        val NONE = TestFolders(emptyList(), emptyList(), emptyList())
    }
}

/**
 * A source set whose classes a classpath lacks: no worktree of the repository has built them for a variant the sources can
 * compile against.
 *
 * @property module the directory of the module that has the source set
 * @property classes what the build calls its classes, such as `debug test fixtures`
 * @property sources the source set's directories that exist
 * @property task the path of the Gradle task that compiles it, or null when a sync named none
 * @property build the directory of the Gradle build the task is in, relative to the checkout and empty for the checkout's own
 * @property generated whether the build generates sources for it by annotation processing: a sync found a task that does.
 * Said of a module's unit tests, its test fixtures and a source set no lint model covers
 */
data class Unbuilt(
    val module: String,
    val classes: String,
    val sources: List<Path>,
    val task: String?,
    val build: String,
    val generated: Boolean = false,
) {
    /** The source set as a sentence names it. */
    val named: String = "the $classes of ${module.ifEmpty { "the root project" }}"

    /** The task that builds the classes as a sentence names it, with its build when that is not the checkout's own, or null without one. */
    val builder: String? = task?.let { if (build.isEmpty()) it else "$it in the build at $build" }
}

/**
 * What a module's sources compile against, read from the lint model the Android Gradle plugin writes during a build.
 *
 * @property module the module's directory, relative to the checkout
 * @property test whether lint is to take the sources for test sources
 * @property android whether the Android Gradle plugin builds the module for Android, and not as a plain JVM library
 * @property boot the jars of the platform the sources compile against
 * @property entries dependency classes and the module's own compiled classes, in classpath order
 * @property friends the module's own compiled classes, whose internal declarations its sources may use
 * @property compileTarget the Android SDK the module compiles against, as the lint model names it, or empty without one
 * @property manifest what lint needs to know from the module's manifest, or null when the model has none of it
 * @property lint the lint settings the build wrote into the model
 * @property origin the directory the model was read from
 * @property stamp changes whenever the model this was read from changes, a module of the repository on the classpath is rebuilt
 * or a file under a class directory among [entries] is added, removed or written again
 * @property sources the module's source directories whose declarations the sources may use
 * @property compiled when the module's own classes were last compiled, in epoch milliseconds, or 0 when they never were
 * @property uses the other modules of the build on the classpath, by directory
 * @property modeled whether a lint model covers the sources. Without one the classpath is the main sources' with what a sync
 * found for the source set
 * @property checks the lint checks the libraries on the classpath ship, which lint runs beside the build's own
 * @property variant the variant the sources compile for, as the build names it
 * @property library whether the build makes a library of the module, and not an application or another module that is built
 * into one
 * @property facts what else the lint model says the Gradle lint task gives lint for the sources
 * @property unbuilt the source sets the sources compile against whose classes are not among [entries]
 * @property stale the Kotlin files of the test fixtures whose classes among [entries] stand for a jar that is gone, that were
 * written after those classes and, when another worktree built them, differ from its copy
 * @property generates the source set that holds the sources, built or not, when the build generates sources for it by
 * annotation processing, or null: said of a module's unit tests, its test fixtures and a source set no lint model covers
 * @property classes what the class directories among [entries] held when this was read
 */
data class ModuleClasspath(
    val module: String,
    val test: Boolean,
    val android: Boolean,
    val boot: List<Path>,
    val entries: List<Path>,
    val friends: List<Path>,
    val compileTarget: String,
    val manifest: ManifestFacts?,
    val lint: LintOptions,
    val origin: Path,
    val stamp: String,
    val sources: List<Path>,
    val compiled: Long,
    val uses: List<String>,
    val modeled: Boolean,
    val checks: List<Path>,
    val variant: String,
    val library: Boolean,
    val facts: SourceFacts,
    val unbuilt: List<Unbuilt>,
    val stale: List<Path>,
    val generates: Unbuilt?,
    val classes: ClassListing,
) {
    /** Where the classpath was read from and how much of it there is, as an event log's line says it of a run that went wrong. */
    fun described(exists: (Path) -> Boolean): String =
        "$origin $variant, ${boot.count(exists)} of ${boot.size} boot and ${entries.count(exists)} of ${entries.size} entries there, " +
            "stamp ${sha256(stamp).take(STAMP_SHOWN)}"

    /** Names everything a compiler session for this classpath is built from. Equal for worktrees that share build outputs. */
    val identity: String = sha256(listOf(stamp, module, test, android, compileTarget, boot, entries, friends).joinToString("|"))

    /**
     * This classpath as the sources have it for [variant], which compiles against [entries] where this one's variant does
     * against its own. [gained] lists the class directories among [entries] that are not among this one's.
     */
    fun of(variant: String, entries: List<Path>, gained: ClassListing): ModuleClasspath =
        copy(
            variant = variant,
            entries = entries,
            stamp = "$stamp|$variant|${entries.hashCode()}|${gained.contents}",
            classes = classes + gained
        )
}

private const val STAMP_SHOWN = 8
