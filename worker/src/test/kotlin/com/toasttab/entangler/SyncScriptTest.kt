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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.analyzer.api.strings
import com.toasttab.entangler.analyzer.buf.buf
import com.toasttab.entangler.analyzer.detekt.detekt
import com.toasttab.entangler.analyzer.spotless.SpotlessFormat
import com.toasttab.entangler.analyzer.spotless.spotless
import com.toasttab.entangler.workspace.ProjectReport
import com.toasttab.entangler.workspace.WiringReader
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val synced: ProjectWiring by lazy { formatted.build.rootProject() }

private fun format(name: String): SpotlessFormat =
    synced.spotless!!.formats.single { it.name == name }

class SyncScriptTest {
    @Test
    fun `Spotless is reported with each format's steps, what it reads and how it leaves a file`() {
        val spotless = synced.spotless!!

        assertThat(spotless.formats.map { it.name }).containsExactly("kotlin", "notes", "licensed").inOrder()
        assertThat(spotless.formats.map { format -> format.steps.map { it.name } })
            .containsExactly(
                listOf("ktlint"),
                listOf("trimTrailingWhitespace", "endWithNewline"),
                listOf("com.diffplug.spotless.generic.LicenseHeaderStep")
            )
            .inOrder()
        assertThat(spotless.formats.map { it.ending to it.encoding }.distinct()).containsExactly("GIT_ATTRIBUTES_FAST_ALLSAME" to "UTF-8")
        assertThat(spotless.formats.map { it.unable }).containsExactly(null, null, null).inOrder()
        assertThat(format("kotlin").covers("src/main/kotlin/A.kt")).isTrue()
        assertThat(format("kotlin").covers("other/src/main/kotlin/B.kt")).isFalse()
        assertThat(format("notes").covers("notes/a.txt")).isTrue()
        assertThat(spotless.lib.filter { it.substringAfterLast('/').startsWith("spotless-lib-") }).isNotEmpty()
    }

    @Test
    fun `a format is read after Spotless has set it up, which it does only once its task is asked for`() {
        val lists = formatted.build.otherProject().spotless!!.formats.single()

        assertThat(lists.steps.map { it.name }).containsExactly("endWithNewline")
        assertThat(lists.covers("other/names.list")).isTrue()
        assertThat(lists.covers("names.list")).isFalse()
    }

    @Test
    fun `a step is written with the files it names, those of the checkout relative to it`() {
        val state = formatted.build.state(format("kotlin").steps.single().state)
        val written = String(Base64.getDecoder().decode(state.str("bytes")), Charsets.ISO_8859_1)

        assertThat(state.strings("local")).containsExactly(".editorconfig", "built/com/example/rules/1.0/rules-1.0.jar").inOrder()
        assertThat(state.strings("fetched").filterNot { it.startsWith("$ktlintRepository/") }).isEmpty()
        assertThat(state.strings("fetched").map { it.substringAfterLast('/') }).contains("ktlint-cli-$KTLINT.jar")
        assertThat(written).doesNotContain(formatted.build.root.toString())
        assertThat(written).contains("/@entangler-checkout@/.editorconfig")
    }

    @Test
    fun `a jar the build adds to configurations named for Spotless is no file of a step, because Spotless resolves through none`() {
        val state = formatted.build.state(format("kotlin").steps.single().state)

        assertThat((state.strings("local") + state.strings("fetched")).filter { "hooked" in it }).isEmpty()
    }

    @Test
    fun `a format whose steps Gradle cannot resolve is reported as unread, and fails a sync that did not try the network`() {
        val build = FormattedBuild("com.example:missing:1.0")

        build.sync().build()
        val unread = build.rootProject()
        val formats = unread.spotless!!.formats
        val offline = build.sync("--offline").buildAndFail()

        assertThat(formats.single { it.name == "kotlin" }.unable).isNotNull()
        assertThat(formats.single { it.name == "notes" }.unable).isNull()
        assertThat(unread.tasks["spotlessNotesCheck"]).containsExactly("spotless")
        assertThat(unread.tasks).doesNotContainKey("spotlessKotlinCheck")
        assertThat(unread.umbrellas).contains("spotlessCheck")
        assertThat(offline.output).contains("com.example:missing:1.0")
    }

    @Test
    fun `a sync Gradle answers from its configuration cache, with projects isolated from each other, reports what the first did`() {
        val build = FormattedBuild(RULES)
        val flags = arrayOf("--configuration-cache", "-Dorg.gradle.unsafe.isolated-projects=true")

        val first = build.sync(*flags).build()
        val reported = build.reportedFiles()
        build.reported.toFile().deleteRecursively()
        val second = build.sync(*flags).build()

        assertThat(first.output).contains(CONFIGURED)
        assertThat(second.output).doesNotContain(CONFIGURED)
        assertThat(reported.keys).containsAtLeast("%.json", "%other.json")
        assertThat(build.reportedFiles()).isEqualTo(reported)
    }

    @Test
    fun `the tasks KSP and kapt register for a project's source sets are reported as those that generate its sources`() {
        val root = Files.createTempDirectory("generating").toRealPath()
        val reported = root.resolve("reported")
        root.resolve("settings.gradle").writeText("rootProject.name = 'generating'\n")
        root.resolve("build.gradle").writeText(
            """
            plugins {
                id 'org.jetbrains.kotlin.jvm'
                id 'org.jetbrains.kotlin.kapt'
                id 'com.google.devtools.ksp'
                id 'java-test-fixtures'
            }

            dependencies {
                ksp files('processor.jar')
                kspTest files('processor.jar')
                kspTestFixtures files('processor.jar')
            }
            """.trimIndent()
        )

        syncOf(root, reported).build()
        val project = WiringReader(builtIn.parsers).project("", ProjectReport.of(parseObject(reported.resolve("%.json").readText())!!))

        assertThat(project.generates)
            .containsExactly("kaptKotlin", "kaptTestFixturesKotlin", "kaptTestKotlin", "kspKotlin", "kspTestFixturesKotlin", "kspTestKotlin")
            .inOrder()
        assertThat(project.compiles).containsAtLeast("compileKotlin", "compileTestFixturesKotlin", "compileTestKotlin")
    }

    @Test
    fun `the detekt task that check runs is told apart from the ones the plugin registers for each source set`() {
        val detekt = synced.detekt!!

        assertThat(detekt.plain.map { it.name }).containsExactly("detekt")
        assertThat(detekt.typed.map { it.name }).isEmpty()
        assertThat(synced.tasks["detektMain"]).containsExactly("detekt-tr")
    }

    @Test
    fun `detekt is reported with the jars its plugin resolves for it, where Gradle keeps them`() {
        val detekt = synced.detekt!!
        val jars = detekt.classpath.map(Path::of)

        assertThat(detekt.unable).isNull()
        assertThat(jars.map { it.name }).contains("detekt-cli-$DETEKT_VERSION.jar")
        assertThat(jars.size).isGreaterThan(1)
        assertThat(jars.filterNot { it.exists() }).isEmpty()
        assertThat(detekt.pluginClasspath).isEmpty()
    }

    @Test
    fun `a task that only runs analyzers is told apart from one that does other work`() {
        assertThat(synced.tasks["detekt"]).containsExactly("detekt")
        assertThat(synced.tasks["spotlessCheck"]).containsExactly("spotless")
        assertThat(synced.tasks["analyze"]).containsExactly("detekt", "spotless")
        assertThat(synced.tasks).doesNotContainKey("check")
        assertThat(synced.umbrellas).containsAtLeast("check", "build", "everything")
    }

    @Test
    fun `the buf plugin is reported with its executable, its configuration and the workspace it makes of a project with the protobuf plugin`() {
        val service = protobufRepository.build.project("service")
        val buf = service.buf!!

        assertThat(buf.unable).isNull()
        val exe = Path.of(buf.exe!!)
        assertThat(exe.name).isEqualTo(protobufRepository.exeName())
        assertThat(exe.exists()).isTrue()
        assertThat(Path.of(buf.config!!).readText()).isEqualTo(STANDARD_RULES)
        assertThat(buf.formats).isFalse()
        assertThat(buf.modules.filter { it.linted }.map { it.dir to it.name }).contains("service/src/main/proto" to "src-main-proto")
        assertThat(buf.modules.single { it.dir == EXTRACTED }.name).isEqualTo("build-extracted--include--protos-main")
        assertThat(buf.modules.single { it.dir == EXTRACTED }.linted).isFalse()
        assertThat(buf.workspace).contains("STANDARD")
        assertThat(buf.workspace).contains("path: \"src-main-proto\"")
        assertThat(service.tasks["bufLint"]).containsExactly("buf")
        assertThat(service.tasks.keys).containsNoneOf("bufFormatCheck", "bufFormatApply")
    }

    @Test
    fun `a buf configuration in the checkout is reported relative to it, with what names its content`() {
        val buf = protobufRepository.build.project("local").buf!!

        assertThat(buf.config).isEqualTo("local/buf.yaml")
        assertThat(buf.configHash).isEqualTo(sha256(STANDARD_RULES))
        assertThat(buf.workspace).contains("STANDARD")
    }

    @Test
    fun `a project with the buf plugin alone is linted and formatted where it is`() {
        val schema = protobufRepository.build.project("schema")
        val buf = schema.buf!!

        assertThat(buf.dir).isEqualTo("schema")
        assertThat(buf.workspace).isNull()
        assertThat(buf.modules).isEmpty()
        assertThat(buf.config).isEqualTo("schema/buf.yaml")
        assertThat(buf.workspaceFile).isFalse()
        assertThat(buf.formats).isTrue()
        assertThat(schema.tasks.filterValues { it == setOf("buf") }.keys).containsExactly("bufLint", "bufFormatCheck", "bufFormatApply", "check")
    }

    @Test
    fun `the executable that Spotless's buf step runs is a file the step names`() {
        val service = protobufRepository.build.project("service")
        val step = service.spotless!!.formats.single { it.name == "protobuf" }.steps.single()

        assertThat(step.name).isEqualTo("buf")
        assertThat(protobufRepository.build.state(step.state).strings("fetched")).containsExactly(service.buf!!.exe)
    }
}
