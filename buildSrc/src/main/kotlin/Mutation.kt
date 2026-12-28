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

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

/**
 * Adds the task `mutate`, which changes the project's compiled main code a little at a time with PIT and runs the tests that
 * reach each change against it. Nothing depends on it. The report of the changes no test caught is under `build/reports/pitest`.
 */
internal fun Project.mutation() {
    val pitest = toolClasspath("pitest")
    val sources = extensions.getByType<SourceSetContainer>()
    val toolchain = extensions.getByType<JavaToolchainService>().launcherFor(extensions.getByType<JavaPluginExtension>().toolchain)

    dependencies {
        "pitest"(catalog.library("pitest-commandLine"))
        "pitest"(catalog.library("pitest-junit5"))
    }

    tasks.register<Mutate>("mutate") {
        group = "verification"
        description = "Reports the changes PIT makes to the main code that no test catches."
        this.pitest.from(pitest)
        classpath.from(sources.named("test").map { it.runtimeClasspath })
        mutable.from(sources.named("main").map { it.output.classesDirs })
        this.sources.from(sources.named("main").map { it.allSource.sourceDirectories })
        launcher.set(toolchain)
        report.set(layout.buildDirectory.dir("reports/pitest"))
    }
}

/** Starts every JVM that runs the project's tests, for the test task and for [Mutate], with [arguments]. */
internal fun Project.testJvm(vararg arguments: String) {
    tasks.withType<Test>().configureEach {
        jvmArgs(*arguments)
    }
    tasks.withType<Mutate>().configureEach {
        jvmArgs.addAll(*arguments)
    }
}

/** Runs PIT over one project's main code with its tests. */
@DisableCachingByDefault(because = "The arguments its tests' JVMs start with name files by where they are on this machine")
abstract class Mutate
@Inject
constructor(
    private val exec: ExecOperations
) : DefaultTask() {
    /** PIT and its JUnit plugin. */
    @get:Classpath
    abstract val pitest: ConfigurableFileCollection

    /** What the tests run with, the main code included. */
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** The compiled main code, which is what is changed. */
    @get:Classpath
    abstract val mutable: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** What each JVM that runs tests is started with. */
    @get:Input
    abstract val jvmArgs: ListProperty<String>

    /** More of what each JVM that runs tests is started with. Whoever adds one declares what it reads as this task's inputs. */
    @get:Internal
    val jvmArgumentProviders = mutableListOf<CommandLineArgumentProvider>()

    @get:Nested
    abstract val launcher: Property<JavaLauncher>

    @get:OutputDirectory
    abstract val report: DirectoryProperty

    @TaskAction
    fun mutate() {
        val entries = temporaryDir.resolve("classpath")
        entries.writeText(classpath.files.joinToString("\n") { it.path })
        val java = launcher.get().executablePath.asFile.path
        val tool = pitest
        val arguments =
            listOf(
                "--reportDir", report.get().asFile.path,
                "--targetClasses", "com.toasttab.entangler.*",
                "--targetTests", "com.toasttab.entangler.*",
                "--sourceDirs", sources.files.joinToString(",") { it.path },
                "--classPathFile", entries.path,
                "--mutableCodePaths", mutable.files.joinToString(",") { it.path },
                "--jvmArgs", (jvmArgs.get() + jvmArgumentProviders.flatMap { it.asArguments() }).joinToString(","),
                "--threads", (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1).toString(),
                "--outputFormats", "XML,HTML",
                "--timestampedReports=false",
            )
        exec.javaexec {
            executable = java
            classpath = tool
            mainClass.set("org.pitest.mutationtest.commandline.MutationCoverageReport")
            args(arguments)
        }
    }
}
