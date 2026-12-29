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

package com.toasttab.entangler.analyzer.lint.sync

import com.android.build.gradle.internal.lint.AndroidLintAnalysisTask
import com.android.build.gradle.internal.lint.AndroidLintTask
import com.android.build.gradle.internal.lint.LintModelWriterTask
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.sync.Android
import com.toasttab.entangler.sync.Checkout
import com.toasttab.entangler.sync.LintSettings
import com.toasttab.entangler.sync.androidLint
import com.toasttab.entangler.sync.at
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

private val FOLLOWED =
    mapOf(
        "lintRelease" to listOf("Release"),
        "lintReportRelease" to listOf("Release"),
        "lintAnalyzeRelease" to listOf("Release"),
        "lintDebug" to listOf("Debug"),
        "lintReportDebug" to listOf("Debug"),
        "lintAnalyzeDebug" to listOf("Debug"),
        "lintTextDebug" to listOf("Debug"),
        "lint" to listOf("Release")
    )

class LintTest {
    private val checkout = Checkout()
    private val project = checkout.project

    @Test
    fun `lint is reported with its version, settings and checks`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(project.file("lint.xml"), project.file("lint-baseline.xml"))))
        project.configurations.create("lintChecks")
        project.dependencies.add("lintChecks", project.files("build-logic/lint-checks/build/libs/lint-checks.jar"))

        val reported = checkout.reported().at("sections").at("lint")

        assertThat(reported.getValue("groovy") as List<*>).isNotEmpty()
        assertThat((reported.getValue("groovy") as List<*>).all { File(it.toString()).isFile }).isTrue()
        assertThat(reported - "groovy").isEqualTo(
            mapOf(
                "agp" to "9.5.1",
                "version" to null,
                "checks" to listOf("build-logic/lint-checks/build/libs/lint-checks.jar"),
                "config" to "lint.xml",
                "baseline" to "lint-baseline.xml",
                "dependencies" to false,
                "classpath" to emptyList<String>(),
                "variants" to FOLLOWED
            )
        )
    }

    @Test
    fun `the jars lint runs from are those the first task that runs it holds`() {
        androidLint(project)
        val fetched = Files.createTempDirectory("fetched").toRealPath().resolve("lint-gradle-32.5.1.jar").toFile()
        project.tasks.named("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java) { it.lintTool.classpath.from(fetched) }
        project.tasks.named("lintRelease", AndroidLintTask::class.java) { it.lintTool.classpath.from(project.file("other.jar")) }

        assertThat(checkout.reported().at("sections").at("lint")["classpath"]).isEqualTo(listOf(fetched.path))
    }

    @Test
    fun `a project with no task that runs lint has the jars of the configuration the plugin resolves lint through`() {
        project.tasks.register("generateDebugLintModel", LintModelWriterTask::class.java) {
            it.outputDirectory.set(project.layout.buildDirectory.dir("lint/Debug"))
        }
        val fetched = Files.createTempDirectory("fetched").toRealPath().resolve("lint-gradle-32.5.1.jar").toFile()
        project.configurations.create("androidLintTool")
        project.dependencies.add("androidLintTool", project.files(fetched))

        assertThat(checkout.reported().at("sections").at("lint")["classpath"]).isEqualTo(listOf(fetched.path))
    }

    @Test
    fun `lint jars Gradle cannot resolve are reported as what it said, with the rest of the project's lint`() {
        androidLint(project)
        project.tasks.named("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java) {
            it.lintTool.classpath.from(project.provider<Any> { error("Could not find com.android.tools.lint:lint-gradle:32.5.1.") })
        }

        val lint = checkout.reported().at("sections").at("lint")

        assertThat(lint["unable"] as String).endsWith("Could not find com.android.tools.lint:lint-gradle:32.5.1.")
        assertThat(lint["classpath"]).isNull()
        assertThat(lint["agp"]).isEqualTo("9.5.1")
    }

    @Test
    fun `the tasks that run lint are told apart from those that rewrite files, the vital ones and those that only move reports`() {
        androidLint(project)

        assertThat(checkout.reported().at("tasks").filterValues { it == listOf("lint") }.keys).containsExactly(
            "lint",
            "lintDebug",
            "lintRelease",
            "lintReportDebug",
            "lintReportRelease",
            "lintAnalyzeDebug",
            "lintAnalyzeRelease",
            "lintTextDebug"
        )
    }

    @Test
    fun `a task that runs nothing but lint is reported with the variants it runs lint for`() {
        androidLint(project)
        project.tasks.register("lintAll") { it.dependsOn("lintDebug", "lintReportRelease") }
        project.tasks.register("verify") { it.dependsOn("lintAll") }

        val variants = checkout.reported().at("sections").at("lint")["variants"] as Map<*, *>

        assertThat(variants).containsAtLeastEntriesIn(FOLLOWED)
        assertThat(variants["lintAll"] as List<*>).containsExactly("Debug", "Release")
        assertThat(variants["verify"] as List<*>).containsExactly("Debug", "Release")
    }

    @Test
    fun `a project that is not an Android one has its settings in a lint extension, and one with neither has none`() {
        androidLint(project)
        project.extensions.add("lint", LintSettings(null, project.file("baseline.xml")))
        val other = checkout.child("other")
        androidLint(other)
        other.extensions.add("android", "no lint settings here")

        val jvm = checkout.reported().at("sections").at("lint")
        val bare = checkout.reported(other).at("sections").at("lint")

        assertThat(jvm["config"]).isNull()
        assertThat(jvm["baseline"]).isEqualTo("baseline.xml")
        assertThat(bare["config"]).isNull()
        assertThat(bare["baseline"]).isNull()
        assertThat(bare["checks"]).isEqualTo(emptyList<String>())
    }

    @Test
    fun `lint that also judges the projects a project depends on is reported as such`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(null, null, checkDependencies = true)))
        val other = checkout.child("other")
        androidLint(other)
        other.extensions.add("android", "no lint settings here")

        assertThat(checkout.reported().at("sections").at("lint")["dependencies"]).isEqualTo(true)
        assertThat(checkout.reported(other).at("sections").at("lint")["dependencies"]).isEqualTo(false)
    }

    @Test
    fun `a setting that is not a file is not reported`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings("lint.xml", project.file("lint-baseline.xml"))))

        val lint = checkout.reported().at("sections").at("lint")

        assertThat(lint["config"]).isNull()
        assertThat(lint["baseline"]).isEqualTo("lint-baseline.xml")
    }

    @Test
    fun `a project the Android Gradle plugin registered no lint task in has no lint`() {
        assertThat(checkout.reported().at("sections")["lint"]).isNull()
    }

    @Test
    fun `settings that cannot say whether lint also judges dependencies are taken not to`() {
        androidLint(project)
        project.extensions.add("lint", Unreadable())

        assertThat(checkout.reported().at("sections").at("lint")["dependencies"]).isEqualTo(false)
    }
}

/** Stands in for lint settings whose properties cannot be read. */
class Unreadable {
    val checkDependencies: Boolean
        get() = error("not known")
}
