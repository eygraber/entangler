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

package com.toasttab.entangler.analyzer.detekt

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Unbuilt
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val CONTENT =
    """package app.list

import app.Helpers.make
import app.Built
import app.other.Elsewhere
import java.util.UUID

class ListTest
"""

class UnbuiltTest {
    private val root: Path = Files.createTempDirectory("unbuilt").toRealPath()
    private val tests = root.resolve("src/test/kotlin")
    private val main = root.resolve("src/main/kotlin")
    private val classes = root.resolve("build/classes")
    private val own = file(tests, "app/list/ListTest.kt")

    private fun file(directory: Path, name: String): Path =
        directory.resolve(name).also {
            it.parent.createDirectories()
            it.writeText("")
        }

    private fun found(): List<String> =
        unbuilt(own, CONTENT, listOf(main, tests), listOf(classes)).map { root.relativize(it).toString() }

    @Test
    fun `a name is filed where a file is named for it in the content's package or along an import, and not as a member`() {
        val fixtures = root.resolve("src/testFixtures/java")
        file(fixtures, "app/Built.java")
        file(fixtures, "app/Helpers.kt")
        file(fixtures, "app/list/Base.java")
        file(fixtures, "app/other/Elsewhere.kt")

        assertThat(filed(CONTENT, listOf(fixtures), setOf("Built"))).isTrue()
        assertThat(filed(CONTENT, listOf(fixtures), setOf("Base"))).isTrue()
        assertThat(filed(CONTENT, listOf(fixtures), setOf("other"))).isTrue()
        assertThat(filed(CONTENT, listOf(fixtures), setOf("make"))).isFalse()
        assertThat(filed(CONTENT, listOf(fixtures), setOf("UUID", "Absent"))).isFalse()
        assertThat(filed(CONTENT, listOf(main), setOf("Built"))).isFalse()
    }

    @Test
    fun `a name no source file accounts for is laid to the unbuilt source set of its file that the build generates code for`() {
        val suite = Unbuilt("app", "debugSuite classes", listOf(tests), ":app:compileDebugSuiteJavaWithJavac", "", generated = true)
        val visible = listOf(main, tests)

        assertThat(generated(suite, own, CONTENT, visible, setOf("DaggerListComponent"))).isTrue()
        assertThat(generated(suite, own, CONTENT, visible, setOf("Built", "DaggerListComponent"))).isTrue()
    }

    @Test
    fun `a name is not laid to generated code when a source file accounts for it, the build generates none or the file is of another source set`() {
        val suite = Unbuilt("app", "debugSuite classes", listOf(tests), ":app:compileDebugSuiteJavaWithJavac", "", generated = true)
        val visible = listOf(main, tests)
        file(main, "app/Built.kt")
        file(tests, "app/list/Beside.kt")

        assertThat(generated(suite, own, CONTENT, visible, setOf("Built", "Beside"))).isFalse()
        assertThat(generated(suite.copy(generated = false), own, CONTENT, visible, setOf("DaggerListComponent"))).isFalse()
        assertThat(generated(suite.copy(sources = listOf(main)), own, CONTENT, visible, setOf("DaggerListComponent"))).isFalse()
        assertThat(generated(suite, own, CONTENT, visible, emptySet())).isFalse()
    }

    @Test
    fun `a name is the module's own when it is used bare from the file's package or imported from a package the sources have`() {
        file(main, "app/di/Graph.kt")
        val content =
            """
            package app

            import app.di.DaggerGraph
            import flags.FLAG

            fun made() = DaggerApp.create() to DaggerGraph.create() to FLAG to Keys.OTHER
            """.trimIndent()
        val visible = listOf(main, tests)

        assertThat(ownName(content, visible, "DaggerApp", 6, 14)).isTrue()
        assertThat(ownName(content, visible, "DaggerGraph", 6, 36)).isTrue()
        assertThat(ownName(content, visible, "DaggerGraph", 3, 1)).isTrue()
        assertThat(ownName(content, visible, "FLAG", 6, 60)).isFalse()
        assertThat(ownName(content, visible, "FLAG", 4, 1)).isFalse()
        assertThat(ownName(content, visible, "OTHER", 6, 73)).isFalse()
        assertThat(ownName(content, visible, "create", 6, 24)).isFalse()
    }

    @Test
    fun `a name the build may generate is told with the task that makes it, or with Gradle when a sync named none`() {
        val told =
            "No source file here declares DaggerApp. The build generates sources for the debug unit tests of app: " +
                "if DaggerApp is one it generates, "
        val checked = ", and the file is checked again here once that has run."

        assertThat(ungenerated("DaggerApp", Unbuilt("app", "debug unit tests", emptyList(), ":app:compileDebugUnitTestKotlin", "", true)))
            .isEqualTo("$told:app:compileDebugUnitTestKotlin makes it$checked")
        assertThat(ungenerated("DaggerApp", Unbuilt("app", "debug unit tests", emptyList(), null, "", true)))
            .isEqualTo("${told}compiling them with Gradle makes it$checked")
    }

    @Test
    fun `a file an import names and the files beside the target are found when the build has no class for them`() {
        file(tests, "app/Helpers.kt")
        file(main, "app/other/Elsewhere.kt")
        file(tests, "app/list/Beside.kt")
        file(tests, "app/unrelated/Unrelated.kt")

        assertThat(found())
            .containsExactly("src/main/kotlin/app/other/Elsewhere.kt", "src/test/kotlin/app/Helpers.kt", "src/test/kotlin/app/list/Beside.kt")
            .inOrder()
    }

    @Test
    fun `a file the build has a class for, as a class or as a file of functions, is left out`() {
        file(tests, "app/Helpers.kt")
        file(tests, "app/Built.kt")
        file(tests, "app/list/Beside.kt")
        file(classes, "app/Built.class")
        file(classes, "app/list/BesideKt.class")

        assertThat(found()).containsExactly("src/test/kotlin/app/Helpers.kt")
    }
}
