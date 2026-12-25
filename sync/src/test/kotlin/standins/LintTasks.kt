package com.android.build.gradle.internal.lint

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty

/** Stand in for the Android Gradle plugin's lint tasks: their names, and where the two that handle a lint model keep it. */
abstract class AndroidLintTask : DefaultTask()

abstract class AndroidLintTextOutputTask : DefaultTask()

abstract class AndroidLintGlobalTask : DefaultTask()

abstract class AndroidLintCopyReportTask : DefaultTask()

abstract class AndroidLintAnalysisTask : DefaultTask() {
    abstract val lintModelDirectory: DirectoryProperty
}

abstract class LintModelWriterTask : DefaultTask() {
    abstract val outputDirectory: DirectoryProperty
}
