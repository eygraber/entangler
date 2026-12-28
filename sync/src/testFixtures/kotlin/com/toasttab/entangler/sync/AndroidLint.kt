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

import com.android.build.gradle.internal.lint.AndroidLintAnalysisTask
import com.android.build.gradle.internal.lint.AndroidLintCopyReportTask
import com.android.build.gradle.internal.lint.AndroidLintGlobalTask
import com.android.build.gradle.internal.lint.AndroidLintTask
import com.android.build.gradle.internal.lint.AndroidLintTextOutputTask
import com.android.build.gradle.internal.lint.LintModelWriterTask
import org.gradle.api.Project
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider

/** Stands in for the `android` extension. */
class Android(
    val lint: LintSettings
)

/** Stands in for the Android Gradle plugin's transform of a library to the lint checks it ships: here, the library's own jar. */
abstract class ShippedChecks : TransformAction<TransformParameters.None> {
    @get:InputArtifact
    abstract val library: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        outputs.file(library.get().asFile)
    }
}

/** Stands in for the build's lint settings. */
class LintSettings(
    val lintConfig: Any?,
    val baseline: Any?,
    val checkDependencies: Boolean = false
)

/** The lint tasks the Android Gradle plugin registers for a project with a debug and a release variant, whose `lint` runs [usual]. */
fun androidLint(project: Project, usual: String = "Release") {
    val tasks = project.tasks
    for (variant in listOf("Release", "Debug")) {
        tasks.register("lint$variant", AndroidLintTask::class.java)
        tasks.register("lintReport$variant", AndroidLintTask::class.java)
        tasks.register("lintAnalyze$variant", AndroidLintAnalysisTask::class.java) {
            it.lintModelDirectory.set(project.layout.buildDirectory.dir("intermediates/lint_model/$variant"))
        }
        tasks.register("generate${variant}LintModel", LintModelWriterTask::class.java) {
            it.outputDirectory.set(project.layout.buildDirectory.dir("intermediates/lint_model/$variant"))
        }
        tasks.register("lintFix$variant", AndroidLintTask::class.java)
        tasks.register("updateLintBaseline$variant", AndroidLintTask::class.java)
        tasks.register("lintVital$variant", AndroidLintTask::class.java)
        tasks.register("copy${variant}LintReports", AndroidLintCopyReportTask::class.java)
    }
    tasks.register("generateBrokenLintModel", LintModelWriterTask::class.java)
    tasks.register("lintTextDebug", AndroidLintTextOutputTask::class.java)
    tasks.register("lint", AndroidLintGlobalTask::class.java) { it.dependsOn("lint$usual") }
}

/** The POM of the library the fixtures' repository holds. */
const val POM =
    """<project><modelVersion>4.0.0</modelVersion><groupId>lib</groupId><artifactId>added</artifactId><version>1</version></project>"""
