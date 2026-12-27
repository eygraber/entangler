package com.android.build.gradle.internal.lint

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Nested

/** Stand in for the Android Gradle plugin's lint tasks: their names, and where the two that handle a lint model keep it. */
abstract class AndroidLintTask : DefaultTask() {
    @get:Nested
    abstract val lintTool: LintTool
}

abstract class AndroidLintTextOutputTask : DefaultTask()

abstract class AndroidLintGlobalTask : DefaultTask()

abstract class AndroidLintCopyReportTask : DefaultTask()

abstract class AndroidLintAnalysisTask : DefaultTask() {
    @get:Nested
    abstract val lintTool: LintTool
    abstract val lintModelDirectory: DirectoryProperty
}

/** Stands in for what a lint task holds of the lint it runs. */
abstract class LintTool {
    abstract val classpath: ConfigurableFileCollection
}

abstract class LintModelWriterTask : DefaultTask() {
    abstract val outputDirectory: DirectoryProperty
}
