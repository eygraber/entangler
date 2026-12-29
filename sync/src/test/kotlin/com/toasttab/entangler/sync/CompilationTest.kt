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

import com.android.build.api.dsl.KotlinMultiplatformAndroidHostTestCompilation
import com.android.build.gradle.internal.lint.AndroidLintAnalysisTask
import com.android.build.gradle.internal.lint.AndroidLintTask
import com.android.build.gradle.internal.lint.LintModelWriterTask
import com.google.common.truth.Truth.assertThat
import org.gradle.api.Task
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Usage
import org.gradle.api.file.FileCollection
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.Provider
import org.junit.jupiter.api.Test
import java.io.File

class CompilationTest {
    private val checkout = Checkout()
    private val project = checkout.project

    @Test
    fun `where the lint models are is reported, the usual variant's first`() {
        androidLint(project)

        assertThat(checkout.reported().at("compile")).isEqualTo(
            mapOf(
                "models" to listOf("build/intermediates/lint_model/Release", "build/intermediates/lint_model/Debug"),
                "writers" to listOf("generateReleaseLintModel", "generateDebugLintModel"),
                "libraries" to null,
                "apart" to null,
                "hostTests" to null
            )
        )
    }

    @Test
    fun `a project whose test fixtures the sources use is reported as lending them`() {
        androidLint(project)
        val lender = checkout.child("lender")
        lender.pluginManager.apply("java-library")
        lender.pluginManager.apply("java-test-fixtures")
        project.configurations.create("compileClasspath")
        val tests = project.configurations.create("testCompileClasspath")
        tests.attributes.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, Usage.JAVA_API))
        project.dependencies.add("testCompileClasspath", project.dependencies.testFixtures(lender))
        val model = checkout.file("build/intermediates/lint_model/Release/module.xml")
        checkout.file("build.gradle").setLastModified(model.lastModified() + 2_000)

        val libraries = checkout.reported().at("compile")["libraries"]

        assertThat(libraries).isEqualTo(mapOf("main" to emptyList<String>(), "test" to listOf("project::lender", "fixtures::lender")))
    }

    @Test
    fun `a project whose sources use its own test fixtures is reported as lending them to itself`() {
        androidLint(project)
        project.pluginManager.apply("java-library")
        project.pluginManager.apply("java-test-fixtures")
        val model = checkout.file("build/intermediates/lint_model/Release/module.xml")
        checkout.file("build.gradle").setLastModified(model.lastModified() + 2_000)

        val libraries = checkout.reported().at("compile")["libraries"]

        assertThat(libraries).isEqualTo(mapOf("main" to emptyList<String>(), "test" to listOf("fixtures:${project.path}")))
    }

    @Test
    fun `a build script written after the lint model has the libraries it compiles against now reported, and one written before has none`() {
        androidLint(project)
        val repository = checkout.file("repository/lib/added/1/added-1.jar").parentFile
        checkout.file("repository/lib/added/1/added-1.pom", POM)
        project.repositories.maven { it.url = checkout.file("repository/marker").parentFile.toURI() }
        project.configurations.create("compileClasspath")
        project.configurations.create("testCompileClasspath").extendsFrom(project.configurations.getByName("compileClasspath"))
        project.dependencies.add("compileClasspath", "lib:added:1")
        project.dependencies.add("compileClasspath", project.files("local.jar"))
        val beside = checkout.child("beside").also { it.configurations.create("default") }
        project.dependencies.add("compileClasspath", beside)
        val model = checkout.file("build/intermediates/lint_model/Release/module.xml")
        val script = checkout.file("build.gradle")
        val jar = File(repository, "added-1.jar").path

        script.setLastModified(model.lastModified() + 2_000)
        val after = checkout.reported().at("compile")["libraries"]
        script.setLastModified(model.lastModified() - 2_000)
        val before = checkout.reported().at("compile")["libraries"]

        assertThat(after).isEqualTo(mapOf("main" to listOf("project::beside", jar), "test" to listOf("project::beside", jar)))
        assertThat(before).isNull()
    }

    @Test
    fun `a project with sources no lint model is written for has what they compile against reported`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(null, null)))
        project.configurations.create("debugScreenshotTestCompileClasspath")
        project.dependencies.add("debugScreenshotTestCompileClasspath", checkout.child("beside").also { it.configurations.create("default") })
        checkout.file("src/screenshotTestDebug/kotlin/Shot.kt")

        assertThat(checkout.reported().at("compile")["libraries"]).isEqualTo(mapOf("screenshotTest" to listOf("project::beside")))
    }

    @Test
    fun `what each kind of source set a project has compiles against is reported, the kinds being those a variant has a classpath for`() {
        androidLint(project)
        project.tasks.register("lintAnalyzeDebugAndroidTest", AndroidLintAnalysisTask::class.java) {
            it.lintModelDirectory.set(project.layout.buildDirectory.dir("intermediates/android_test_lint_model/Debug"))
        }
        project.extensions.add("android", Android(LintSettings(null, null)))
        project.configurations.create("debugCompileClasspath")
        listOf("ScreenshotTest", "AndroidTest", "UnitTest", "Benchmark").forEach { project.configurations.create("debug${it}CompileClasspath") }
        checkout.file("src/screenshotTestDebug/kotlin/Shot.kt")
        checkout.file("src/androidTest/kotlin/OnDevice.kt")
        checkout.file("src/main/kotlin/A.kt")
        checkout.file("src/test/kotlin/ATest.kt")

        val libraries = checkout.reported().at("compile")["libraries"] as Map<*, *>

        assertThat(libraries.keys).containsExactly("androidTest", "screenshotTest")
    }

    @Test
    fun `the host tests of a multiplatform project's Android target are reported as their compilation declares them`() {
        androidLint(project)
        project.configurations.create("tests")
        project.dependencies.add("tests", checkout.child("beside").also { it.configurations.create("default") })
        val compile = project.tasks.register("compileTests")
        val main = SourcesCompilation(listOf(sources("src/commonMain/kotlin")))
        val tests =
            HostTestCompilation(
                listOf(sources("src/androidHostTest/kotlin"), sources("src/commonTest/kotlin")),
                setOf(main),
                "tests",
                CompilationOutput(project.files("build/tests")),
                compile
            )
        project.extensions.add("kotlin", Multiplatform(listOf(Target(listOf(main, tests)))))

        assertThat(checkout.reported().at("compile")["hostTests"]).isEqualTo(
            mapOf(
                "sources" to listOf("src/androidHostTest/kotlin", "src/commonTest/kotlin"),
                "main" to listOf("src/commonMain/kotlin"),
                "libraries" to listOf("project::beside"),
                "classes" to listOf("build/tests"),
                "task" to "compileTests"
            )
        )
    }

    @Test
    fun `a multiplatform project without Android host tests reports none, and neither does a project of one platform`() {
        androidLint(project)
        val single = checkout.reported().at("compile")
        project.extensions.add("kotlin", Multiplatform(listOf(Target(listOf(SourcesCompilation(emptyList()))))))

        assertThat(single["hostTests"]).isNull()
        assertThat(checkout.reported().at("compile")["hostTests"]).isNull()
    }

    private fun sources(directory: String): SourceSet =
        SourceSet(project.objects.sourceDirectorySet("kotlin", directory).also { it.srcDir(directory) })

    @Test
    fun `the lint checks an Android library ships are reported with what the sources compile against`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(null, null)))
        val jar = checkout.file("repository/lib/added/1/added-1.jar").path
        checkout.file("repository/lib/added/1/added-1.pom", POM)
        project.repositories.maven { it.url = checkout.file("repository/marker").parentFile.toURI() }
        val type = Attribute.of("artifactType", String::class.java)
        project.dependencies.registerTransform(ShippedChecks::class.java) {
            it.from.attribute(type, "jar")
            it.to.attribute(type, "android-lint")
        }
        project.configurations.create("debugScreenshotTestCompileClasspath")
        project.dependencies.add("debugScreenshotTestCompileClasspath", "lib:added:1")
        checkout.file("src/screenshotTestDebug/kotlin/Shot.kt")

        assertThat(checkout.reported().at("compile")["libraries"]).isEqualTo(mapOf("screenshotTest" to listOf("lint:$jar")))
    }

    /**
     * An Android project whose `lint` runs debug, with the configurations its debug and release variants compile the sources
     * named by [suffix] against: both what `implementation` declares, and each what the configuration named for it does.
     */
    private fun variants(suffix: String = "CompileClasspath") {
        androidLint(project, usual = "Debug")
        project.tasks.register("lintAnalyzeDebugUnitTest", AndroidLintAnalysisTask::class.java)
        project.extensions.add("android", Android(LintSettings(null, null)))
        checkout.file("repository/lib/added/1/added-1.jar")
        checkout.file("repository/lib/added/1/added-1.pom", POM)
        project.repositories.maven { it.url = checkout.file("repository/marker").parentFile.toURI() }
        val type = Attribute.of("artifactType", String::class.java)
        project.dependencies.registerTransform(ShippedChecks::class.java) {
            it.from.attribute(type, "jar")
            it.to.attribute(type, "android-classes-jar")
        }
        val shared = project.configurations.create("implementation")
        for (variant in listOf("debug", "release")) {
            project.configurations.create("$variant$suffix").extendsFrom(shared, project.configurations.create("${variant}Implementation"))
        }
        project.dependencies.add("implementation", checkout.child("shared").also { it.configurations.create("default") })
    }

    @Test
    fun `what the usual variant compiles against and another the project lints does not is reported, and the reverse`() {
        variants()
        project.dependencies.add("debugImplementation", "lib:added:1")
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })
        project.dependencies.add("releaseImplementation", checkout.child("quiet").also { it.configurations.create("default") })
        val jar = checkout.file("repository/lib/added/1/added-1.jar").path

        assertThat(checkout.reported().at("compile")["apart"]).isEqualTo(
            mapOf(
                "from" to "debug",
                "main" to
                    mapOf("Release" to mapOf("lacks" to listOf("library:lib:added", "project::beside", jar), "has" to listOf("project::quiet")))
            )
        )
    }

    @Test
    fun `the unit tests' compile classpaths are told apart as the main sources' are`() {
        variants("UnitTestCompileClasspath")
        project.configurations.create("debugCompileClasspath")
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })

        assertThat(checkout.reported().at("compile")["apart"]).isEqualTo(
            mapOf("from" to "debug", "test" to mapOf("Release" to mapOf("lacks" to listOf("project::beside"), "has" to emptyList<String>())))
        )
    }

    @Test
    fun `variants that declare the same or resolve to the same are not told apart`() {
        variants()
        val alike = checkout.reported().at("compile")["apart"]
        project.dependencies.add("debugImplementation", checkout.child("shared"))
        val same = checkout.reported().at("compile")["apart"]

        assertThat(alike).isNull()
        assertThat(same).isNull()
    }

    @Test
    fun `a variant Gradle cannot resolve whole is not told apart`() {
        variants()
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })
        project.dependencies.add("debugImplementation", "lib:missing:1")

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `a variant other than the usual one that Gradle cannot resolve whole is not told apart`() {
        variants()
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })
        project.dependencies.add("releaseImplementation", "lib:missing:1")

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `a variant whose compile classpath may not be resolved is not told apart`() {
        variants()
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })
        project.configurations.getByName("releaseCompileClasspath").isCanBeResolved = false

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `a kind of source set whose compile classpath may not be resolved has nothing reported that it compiles against`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(null, null)))
        project.configurations.create("debugScreenshotTestCompileClasspath").isCanBeResolved = false
        project.dependencies.add("debugScreenshotTestCompileClasspath", checkout.child("beside").also { it.configurations.create("default") })
        checkout.file("src/screenshotTestDebug/kotlin/Shot.kt")

        assertThat(checkout.reported().at("compile")["libraries"]).isEqualTo(mapOf("screenshotTest" to emptyList<String>()))
    }

    @Test
    fun `an Android project whose variants have no compile classpath has none to tell apart`() {
        androidLint(project, usual = "Debug")
        project.extensions.add("android", Android(LintSettings(null, null)))

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `a project that is not an Android one has no variants to tell apart`() {
        androidLint(project, usual = "Debug")
        project.configurations.create("debugCompileClasspath").extendsFrom(project.configurations.create("debugImplementation"))
        project.configurations.create("releaseCompileClasspath")
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `a project whose lint task is one variant's has no usual variant, so its models are in the order of their tasks' names`() {
        project.tasks.register("lint", AndroidLintTask::class.java)
        for (variant in listOf("Release", "Debug")) {
            project.tasks.register("generate${variant}LintModel", LintModelWriterTask::class.java) {
                it.outputDirectory.set(project.layout.buildDirectory.dir("lint/$variant"))
            }
        }

        assertThat(checkout.reported().at("compile")["models"]).isEqualTo(listOf("build/lint/Debug", "build/lint/Release"))
    }

    @Test
    fun `a project the Android Gradle plugin registered no lint task in reports nothing of what it compiles against`() {
        assertThat(checkout.reported()["compile"]).isNull()
    }

    @Test
    fun `the jars a project offers its dependents are those of the usual variant first`() {
        androidLint(project)
        for ((variant, artifacts) in mapOf(
            "release" to listOf("android-classes-jar", "r-class-jar"),
            "debug" to listOf("android-classes-jar")
        )) {
            project.configurations.create("${variant}ApiElements") { elements ->
                elements.isCanBeResolved = false
                artifacts.forEach { type ->
                    elements.outgoing.artifact(project.file("build/$variant/$type.jar")) { it.type = type }
                }
                elements.outgoing.artifact(project.file("build/$variant/classes")) { it.type = "android-classes-directory" }
            }
        }
        project.configurations.create("debugTestFixturesApiElements") { elements ->
            elements.isCanBeResolved = false
            elements.outgoing.capability("fixture:fixture-test-fixtures:1")
            elements.outgoing.artifact(project.file("build/fixtures.jar")) { it.type = "android-classes-jar" }
        }
        project.configurations.create("resolvedApiElements") { it.outgoing.artifact(project.file("build/resolved.jar")) }

        assertThat(checkout.reported()["offers"]).isEqualTo(
            listOf(
                listOf("build/release/android-classes-jar.jar", "build/release/r-class-jar.jar"),
                listOf("build/debug/android-classes-jar.jar")
            )
        )
    }

    /** These stand in for what the Kotlin plugin declares of a multiplatform project, by the names of its properties. */
    class Multiplatform(
        val targets: List<Target>
    )

    class Target(
        val compilations: List<Any>,
        val platformType: String = "androidJvm"
    )

    class SourceSet(
        val kotlin: SourceDirectorySet
    )

    class CompilationOutput(
        val classesDirs: FileCollection
    )

    class SourcesCompilation(
        val allKotlinSourceSets: List<SourceSet>,
        val compilationName: String = "main"
    )

    class HostTestCompilation(
        val allKotlinSourceSets: List<SourceSet>,
        val associatedCompilations: Set<Any>,
        val compileDependencyConfigurationName: String,
        val output: CompilationOutput,
        val compileTaskProvider: Provider<out Task>,
        val compilationName: String = "hostTest"
    ) : KotlinMultiplatformAndroidHostTestCompilation
}
