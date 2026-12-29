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

import com.google.common.truth.Truth.assertThat
import com.google.devtools.ksp.gradle.KspAATask
import org.gradle.jvm.tasks.Jar
import org.jetbrains.kotlin.gradle.internal.KaptWithoutKotlincTask
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class ProjectReaderTest {
    private val checkout = Checkout()
    private val project = checkout.project

    @Test
    fun `a project that wires no analysis reports itself and nothing else`() {
        assertThat(checkout.reported()).containsExactly(
            "path", ":",
            "dir", "",
            "script", null,
            "sets", emptyList<String>(),
            "included", emptyList<String>(),
            "compile", null,
            "sections", emptyMap<String, Any>(),
            "offers", emptyList<Any>(),
            "classes", emptyList<String>(),
            "main", null,
            "tasks", emptyMap<String, Any>(),
            "umbrellas", emptyList<String>(),
            "compiles", emptyList<String>(),
            "generates", emptyList<String>(),
            "builders", emptyMap<String, String>()
        )
        assertThat(checkout.reader().read().shared).isEmpty()
    }

    @Test
    fun `a project reports the names of the tasks that compile its source sets`() {
        listOf("compileTestKotlin", "compileJava", "compileDebugUnitTestJavaWithJavac", "compileOnly", "kotlinCompile").forEach {
            project.tasks.register(it)
        }

        assertThat(checkout.reported()["compiles"]).isEqualTo(listOf("compileDebugUnitTestJavaWithJavac", "compileJava", "compileTestKotlin"))
    }

    @Test
    fun `a project reports the tasks that generate sources by annotation processing, which it knows by their types`() {
        project.tasks.register("kspTestKotlin", KspAATask::class.java)
        project.tasks.register("kaptKotlin", KaptWithoutKotlincTask::class.java)
        project.tasks.register("generateProto", KspAATask::class.java)
        project.tasks.register("kspKotlin")

        assertThat(checkout.reported()["generates"]).isEqualTo(listOf("generateProto", "kaptKotlin", "kspTestKotlin"))
    }

    @Test
    fun `a project reports the source sets it has`() {
        checkout.file("src/main/kotlin/A.kt")
        checkout.file("src/androidTest/kotlin/OnDevice.kt")

        assertThat(checkout.reported()["sets"]).isEqualTo(listOf("androidTest", "main"))
    }

    @Test
    fun `a project is reported where it is in the checkout, with its build script when it has one`() {
        val other = checkout.child("other")
        checkout.file("other/build.gradle")

        val reported = checkout.reported(other)

        assertThat(reported["path"]).isEqualTo(":other")
        assertThat(reported["dir"]).isEqualTo("other")
        assertThat(reported["script"]).isEqualTo("other/build.gradle")
    }

    @Test
    fun `a file is named relative to the checkout it is in, however the checkout is named`() {
        val linked = File(checkout.root.parentFile, "${checkout.root.name}-link")
        Files.createSymbolicLink(linked.toPath(), checkout.root.toPath())
        val reader = ProjectReader(project, linked.path)

        assertThat(reader.rel(File(linked, "src/A.kt"))).isEqualTo("src/A.kt")
        assertThat(reader.rel(File(checkout.root, "src/A.kt"))).isEqualTo("src/A.kt")
        assertThat(reader.rel(checkout.root)).isEmpty()
        assertThat(reader.rel(File(checkout.root.path + "-sibling", "A.kt"))).isEqualTo("${checkout.root}-sibling/A.kt")
    }

    @Test
    fun `a JVM project offers its jar and its main classes`() {
        project.pluginManager.apply("java-library")

        val reported = checkout.reported()

        assertThat(reported["offers"]).isEqualTo(listOf(listOf("build/libs/fixture.jar")))
        assertThat(reported["builders"]).isEqualTo(mapOf("build/libs/fixture.jar" to ":jar"))
        assertThat(reported["classes"]).isEqualTo(listOf("build/classes/java/main"))
    }

    @Test
    fun `only the task that writes a jar the project offers is named as what builds it`() {
        project.pluginManager.apply("java-library")
        project.tasks.register("sourcesJar", Jar::class.java) { it.archiveClassifier.set("sources") }
        project.tasks.register("brokenJar", Jar::class.java) { it.destinationDirectory.set(project.provider { error("no directory") }) }

        assertThat(checkout.reported()["builders"]).isEqualTo(mapOf("build/libs/fixture.jar" to ":jar"))
    }

    @Test
    fun `a project with something else under the name of its source sets has no classes`() {
        project.extensions.add("sourceSets", "not source sets")

        assertThat(checkout.reported()["classes"]).isEqualTo(emptyList<String>())
    }

    @Test
    fun `what a configuration declares is told without resolving it`() {
        val declared = project.configurations.create("declared")
        project.dependencies.add("declared", project.files("libs/local.jar"))
        project.dependencies.add("declared", checkout.child("beside"))
        project.dependencies.add("declared", "lib:added:1")

        assertThat(checkout.reader().declared(declared)).containsExactly("libs/local.jar", "project::beside", "lib:added:1")
        assertThat(checkout.reader().declared(null)).isEmpty()
    }

    @Test
    fun `what cannot be read is reported as the first line of the failure, and thrown when Gradle is offline`() {
        val failure = IllegalStateException("could not resolve\nfor these reasons")

        assertThat(checkout.reader().unable(failure)).isEqualTo("java.lang.IllegalStateException: could not resolve")
        project.gradle.startParameter.isOffline = true
        assertThat(runCatching { checkout.reader().unable(failure) }.exceptionOrNull()).isSameInstanceAs(failure)
    }

    @Test
    fun `bytes are named by their SHA-256`() {
        assertThat(sha256(ByteArray(0))).isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    }
}
