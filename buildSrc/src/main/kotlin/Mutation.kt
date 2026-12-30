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
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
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
import java.io.File
import javax.inject.Inject

/**
 * Adds the task `mutate`, which changes compiled main code a little at a time with PIT and runs the tests that reach each
 * change against it. Nothing depends on it. The code is the project's own, and the report of the changes no test caught is
 * under `build/reports/pitest`. With the Gradle property `mutate.of` it is the main code of the project at that path, which
 * this project's tests run from its jar, and the report is under `build/reports/pitest-<that project>`. The survivors of a run
 * are set against the list of accepted ones in the directory of the project whose code it is, or written to it.
 */
internal fun Project.mutation() {
    val pitest = toolClasspath("pitest")
    val sources = extensions.getByType<SourceSetContainer>()
    val toolchain = extensions.getByType<JavaToolchainService>().launcherFor(extensions.getByType<JavaPluginExtension>().toolchain)

    dependencies {
        "pitest"(catalog.library("pitest-commandLine"))
        "pitest"(catalog.library("pitest-junit5"))
    }

    val of = providers.gradleProperty("mutate.of").orNull
    val theirs =
        configurations.named("testRuntimeClasspath").flatMap { classpath ->
            classpath.incoming.artifacts.resolvedArtifacts.map { artifacts ->
                artifacts.filter { (it.id.componentIdentifier as? ProjectComponentIdentifier)?.projectPath == of }.map { it.file }
            }
        }

    tasks.register<Mutate>("mutate") {
        group = "verification"
        description = "Reports the changes PIT makes to the main code that no test catches."
        this.pitest.from(pitest)
        classpath.from(sources.named("test").map { it.runtimeClasspath })
        if (of == null) {
            mutable.from(sources.named("main").map { it.output.classesDirs })
            this.sources.from(sources.named("main").map { it.allSource.sourceDirectories })
            report.set(layout.buildDirectory.dir("reports/pitest"))
            list.set(layout.projectDirectory.file(SURVIVORS))
        } else {
            val directory = of.removePrefix(":").replace(':', '/')
            mutable.from(theirs)
            this.sources.from(isolated.rootProject.projectDirectory.dir("$directory/src/main/kotlin"))
            report.set(layout.buildDirectory.dir("reports/pitest-${directory.replace('/', '-')}"))
            list.set(isolated.rootProject.projectDirectory.file("$directory/$SURVIVORS"))
        }
        launcher.set(toolchain)
        threads.set(
            providers
                .gradleProperty("mutate.threads")
                .map { it.toInt() }
                .orElse((Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1))
        )
        targetClasses.set(providers.gradleProperty("mutate.classes").map { it.split(',') }.orElse(listOf("com.toasttab.entangler.*")))
        every.set(providers.gradleProperty("mutate.classes").map { false }.orElse(true))
        strict.set(providers.gradleProperty("mutate.strict").map { it != "false" }.orElse(false))
        record.set(providers.gradleProperty("mutate.record").map { it != "false" }.orElse(false))
        outputs.upToDateWhen { false }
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

    /** What the tests run with. The main code is put ahead of it, since test fixtures put the project's jar on it instead. */
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** The compiled main code, which is what is changed: directories of classes, or the jar of another project. */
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

    /** How many JVMs run tests at once: the Gradle property `mutate.threads`, or half the machine's processors. */
    @get:Input
    abstract val threads: Property<Int>

    /** The classes that are changed, as PIT's globs: the Gradle property `mutate.classes`, or every class of the project. */
    @get:Input
    abstract val targetClasses: ListProperty<String>

    /** Whether [targetClasses] are every class of the code, so that a recorded run decides the whole of [list]. */
    @get:Input
    abstract val every: Property<Boolean>

    /** Whether a survivor that is not on [list] fails the task: the Gradle property `mutate.strict`. */
    @get:Input
    abstract val strict: Property<Boolean>

    /** Whether the run's survivors are written to [list] and not set against it: the Gradle property `mutate.record`. */
    @get:Input
    abstract val record: Property<Boolean>

    /** The list of the survivors that are accepted, in the directory of the project whose code is changed. It need not exist. */
    @get:Internal
    abstract val list: RegularFileProperty

    @get:Nested
    abstract val launcher: Property<JavaLauncher>

    @get:OutputDirectory
    abstract val report: DirectoryProperty

    @TaskAction
    fun mutate() {
        val entries = temporaryDir.resolve("classpath")
        entries.writeText((mutable.files + classpath.files).joinToString("\n") { it.path })
        val java = launcher.get().executablePath.asFile.path
        val tool = pitest
        val arguments =
            listOf(
                "--reportDir", report.get().asFile.path,
                "--targetClasses", targetClasses.get().joinToString(","),
                "--targetTests", "com.toasttab.entangler.*",
                "--sourceDirs", sources.files.joinToString(",") { it.path },
                "--classPathFile", entries.path,
                "--mutableCodePaths", mutable.files.joinToString(",") { it.path },
                "--jvmArgs", (jvmArgs.get() + jvmArgumentProviders.flatMap { it.asArguments() }).joinToString(","),
                "--threads", threads.get().toString(),
                "--excludedClasses", GENERATED_CLASSES.joinToString(","),
                "--outputFormats", "XML,HTML",
                "--timestampedReports=false",
            )
        exec.javaexec {
            executable = java
            classpath = tool
            mainClass.set("org.pitest.mutationtest.commandline.MutationCoverageReport")
            args(arguments)
        }
        val file = list.get().asFile
        val mutants = mutants(report.get().asFile.resolve("mutations.xml"))
        val accepted = if (file.exists()) listed(file.readText()) else emptyList()
        if (record.get()) {
            record(file, recorded(mutants, accepted, every.get()))
        } else {
            compare(file, compared(mutants, accepted))
        }
    }

    private fun record(file: File, entries: List<Listed>) {
        if (entries.isEmpty()) {
            file.delete()
        } else {
            file.writeText(written(entries))
        }
        logger.lifecycle("$file has ${entries.size} entries, ${entries.count { it.reason == OPEN }} of them open")
    }

    private fun compare(file: File, compared: Compared) {
        if (compared.open.isNotEmpty()) {
            logger.lifecycle("${compared.open.size} survivors are open on $file:\n${compared.open.joinToString("\n") { it.printed() }}")
        }
        if (compared.unlisted.isNotEmpty()) {
            val said = "${compared.unlisted.size} survivors are not on $file"
            logger.lifecycle("$said:\n${compared.unlisted.joinToString("\n") { it.printed() }}")
            if (strict.get()) {
                throw GradleException(said)
            }
        }
    }
}

/** The name of a project's list of accepted survivors, in its directory. */
private const val SURVIVORS = "mutation-survivors.tsv"

/** The classes the compiler and its serialization plugin write whole, which PIT leaves alone. */
private val GENERATED_CLASSES = listOf("*\$\$serializer", "*\$DefaultImpls")
