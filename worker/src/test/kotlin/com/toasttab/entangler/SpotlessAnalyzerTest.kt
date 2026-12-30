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
import com.google.common.truth.Truth.assertWithMessage
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.tool.Rewrite
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.spotless.SpotlessAnalyzer
import com.toasttab.entangler.analyzer.spotless.editorConfigs
import com.toasttab.entangler.analyzer.spotless.settings.SpotlessSettings
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Year
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private val LONG_LINE = "val text = \"${"a".repeat(60)}\"\n"
private const val CONFLICTED = "<<<<<<< ours\nval one = 1\n=======\nval one = 2\n>>>>>>> theirs\n"
private const val LIB = "/gone/modules-2/files-2.1/com.diffplug.spotless/spotless-lib/4.12.0/0a/spotless-lib-4.12.0.jar"

private val analyzer: SpotlessAnalyzer by lazy { SpotlessAnalyzer(formatted.host) }

private fun plan(relPath: String, content: String, checkout: Worktree = formatted.worktree): Plan =
    analyzer.plan(formatted.target(checkout, relPath, content))

private fun findings(relPath: String, content: String, checkout: Worktree = formatted.worktree): List<Finding> =
    assertInstanceOf(Plan.Run::class.java, plan(relPath, content, checkout))
        .body()
        .also {
            assertWithMessage(it.note).that(it.outcome).isEqualTo(Outcome.OK)
        }
        .findings

private fun formatted(relPath: String, content: String): Formatting.Done =
    assertInstanceOf(Formatting.Done::class.java, analyzer.format(formatted.target(formatted.worktree, relPath, content)))

/** A build whose root project reports [format] as its one Spotless format, run from the jar [lib], and [state] as the step named `held`. */
private fun synced(lib: String, format: String, state: String): SyncedEngine {
    val rootProject = """{"path": ":", "dir": "", "sections": {"spotless": {"lib": ["$lib"], "formats": [$format]}}}"""
    return SyncedEngine(rootProject, """{"path": ":app", "dir": "app"}""", mapOf("held" to state))
}

private fun reported(lib: String, format: String, state: String): Plan {
    val engine = synced(lib, format, state)
    return SpotlessAnalyzer(engine.host).plan(engine.target("src/A.kt", "class A\n"))
}

private const val NO_FILES = """{"bytes": "", "local": [], "fetched": []}"""

private fun skipReason(lib: String, format: String, state: String): String =
    assertInstanceOf(Plan.Skip::class.java, reported(lib, format, state)).reason

private fun format(more: String): String =
    """{"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["src/**/*.kt"]}], $more}"""

class SpotlessAnalyzerTest {
    @Test
    fun `a file as the formatter leaves it has no finding, and one it would rewrite is told where it starts to differ`() {
        val rewrite = "Spotless's ktlint would rewrite this file, starting at this line, which would read: val two = 2"

        val tidy = findings("src/main/kotlin/Tidy.kt", "val one = 1\nval two = 2\n")
        val spaced = findings("src/main/kotlin/Spaced.kt", "val one = 1\nval  two = 2\n")

        assertThat(tidy).isEmpty()
        assertThat(spaced).containsExactly(Finding("spotless", "format", rewrite, 2, 0))
    }

    @Test
    fun `what a step reports and cannot correct is a finding under the rule's name, by the property the build overrides`() {
        val tooLong = Finding("spotless", "standard:max-line-length", "Exceeded max line length (40)", 1, 0)

        assertThat(findings("src/main/kotlin/Long.kt", LONG_LINE)).containsExactly(tooLong)
    }

    @Test
    fun `formatting is what Spotless would write, which is nothing from a step that reports what it cannot correct`() {
        val corrected = formatted("src/main/kotlin/Spaced.kt", "val  one = 1\n")
        val reported = formatted("src/main/kotlin/SpacedAndLong.kt", "val  one = 1\n$LONG_LINE")

        assertThat(corrected.content).isEqualTo("val one = 1\n")
        assertThat(corrected.uncorrected).isEmpty()
        assertThat(reported.content).isEqualTo("val  one = 1\n$LONG_LINE")
        assertThat(reported.uncorrectedLines())
            .containsExactly("standard:max-line-length: Exceeded max line length (40)", "  ${LONG_LINE.trim()}")
            .inOrder()
    }

    @Test
    fun `a format's other steps run as well`() {
        val rewrite = "Spotless's trimTrailingWhitespace, endWithNewline would rewrite this file, starting at this line, which would read: one"

        assertThat(findings("notes/a.txt", "one  \ntwo").map { it.message }).containsExactly(rewrite)
        assertThat(formatted("notes/a.txt", "one  \ntwo").content).isEqualTo("one\ntwo\n")
    }

    @Test
    fun `a license header step puts the header on a file without it and keeps the year of one that has it`() {
        val header = HEADER.replace("\$YEAR", Year.now().toString())
        val step = "com.diffplug.spotless.generic.LicenseHeaderStep"
        val rewrite = "Spotless's $step would rewrite this file, starting at this line, which would read: ${header.trim()}"

        assertThat(findings("licensed/a.txt", "text\n").map { it.message }).containsExactly(rewrite)
        assertThat(formatted("licensed/a.txt", "text\n").content).isEqualTo("${header}text\n")
        assertThat(findings("licensed/b.txt", "# Copyright (c) 2020 Example\ntext\n")).isEmpty()
    }

    @Test
    fun `content a step cannot work on fails instead of reporting`() {
        val analysis = assertInstanceOf(Plan.Run::class.java, plan("src/main/kotlin/Conflicted.kt", CONFLICTED)).body()

        assertThat(analysis.outcome).isEqualTo(Outcome.FAILED)
        assertThat(analysis.findings).isEmpty()
        assertThat(analysis.note).startsWith("Spotless's ktlint step could not work on the file: ")
    }

    @Test
    fun `another checkout is formatted by its own editorconfig, with the rule set the first checkout built`() {
        val linked = formatted.linked()
        linked.root.resolve(".editorconfig").writeText("root = true\n")

        assertThat(findings("src/main/kotlin/Wrong.kt", "class Other\n")).isEmpty()
        assertThat(findings("src/main/kotlin/Wrong.kt", "class Other\n", linked).map { it.rule }).containsExactly("standard:filename")
    }

    @Test
    fun `an editorconfig in the file's directory is read again when it is added and when it changes`() {
        val nested = formatted.worktree.root.resolve("src/main/kotlin/nested").createDirectories().resolve(".editorconfig")
        val before = assertInstanceOf(Plan.Run::class.java, plan("src/main/kotlin/nested/Wrong.kt", "class Other\n"))
        val without = findings("src/main/kotlin/nested/Wrong.kt", "class Other\n")

        nested.writeText("[*.kt]\nktlint_standard_filename = enabled\n")
        val after = assertInstanceOf(Plan.Run::class.java, plan("src/main/kotlin/nested/Wrong.kt", "class Other\n"))
        val enabled = findings("src/main/kotlin/nested/Wrong.kt", "class Other\n")
        nested.writeText("[*.kt]\nktlint_standard_filename = disabled\n")
        val disabled = findings("src/main/kotlin/nested/Wrong.kt", "class Other\n")

        assertThat(without).isEmpty()
        assertThat(after.fingerprint).isNotEqualTo(before.fingerprint)
        assertThat(enabled.map { it.rule }).containsExactly("standard:filename")
        assertThat(disabled).isEmpty()
    }

    @Test
    fun `the editorconfig a step names is read again when it changes`() {
        val linked = formatted.linked()
        linked.root.resolve(".editorconfig").writeText("root = true\n")
        val enabled = findings("src/main/kotlin/Wrong.kt", "class Other\n", linked)

        linked.root.resolve(".editorconfig").writeText("root = true\n\n[*.kt]\nktlint_standard_filename = disabled\n")
        val disabled = findings("src/main/kotlin/Wrong.kt", "class Other\n", linked)

        assertThat(enabled.map { it.rule }).containsExactly("standard:filename")
        assertThat(disabled).isEmpty()
    }

    @Test
    fun `every editorconfig from a file's directory up could apply to it`() {
        val configs = editorConfigs(Path.of("/checkout/app/src/A.kt")).map { it.toString() }

        assertThat(configs)
            .containsExactly("/checkout/app/src/.editorconfig", "/checkout/app/.editorconfig", "/checkout/.editorconfig", "/.editorconfig")
            .inOrder()
    }

    @Test
    fun `a file no format covers is not Spotless's to check`() {
        assertThat(plan("docs/Sample.kt", "val one = 1\n")).isEqualTo(Plan.NotApplicable)
    }

    @Test
    fun `a jar Gradle fetched that is gone is the reason Spotless does not run`() {
        val steps = format(""""steps": [{"name": "ktlint", "state": "held"}]""")
        val there = Files.createTempFile("spotless-lib", ".jar").toString()

        val step = skipReason(there, steps, """{"bytes": "", "local": [], "fetched": ["/gone/ktlint-cli-1.8.0.jar"]}""")
        val lib = skipReason(LIB, steps, """{"bytes": "", "local": [], "fetched": []}""")

        assertThat(step).isEqualTo("ktlint-cli-1.8.0.jar that Gradle fetched for Spotless is gone: run bin/entangle sync")
        assertThat(lib).isEqualTo("spotless-lib-4.12.0.jar that Gradle fetched for Spotless is gone: run bin/entangle sync")
    }

    @Test
    fun `a rule jar of the checkout that no worktree has built is the reason Spotless does not run`() {
        val steps = format(""""steps": [{"name": "ktlint", "state": "held"}]""")
        val there = Files.createTempFile("spotless-lib", ".jar").toString()

        val reason = skipReason(there, steps, """{"bytes": "", "local": [".editorconfig", "rules/build/libs/rules.jar"], "fetched": []}""")

        assertThat(reason).isEqualTo("no worktree has built rules/build/libs/rules.jar (the sync named no task that builds it)")
    }

    @Test
    fun `a rule jar of the checkout that is not whole is the reason Spotless does not run`() {
        val steps = format(""""steps": [{"name": "ktlint", "state": "held"}]""")
        val there = Files.createTempFile("spotless-lib", ".jar").toString()
        val engine = synced(there, steps, """{"bytes": "", "local": ["rules/build/libs/rules.jar"], "fetched": []}""")
        val jar = jarOf(engine.synced.main.resolve("rules/build/libs/rules.jar").also { it.parent.createDirectories() }, "a rule")

        val whole = SpotlessAnalyzer(engine.host).plan(engine.target("src/A.kt", "class A\n"))
        jar.writeBytes(jar.readBytes().let { it.copyOf(it.size / 2) })
        val partial = SpotlessAnalyzer(engine.host).plan(engine.target("src/A.kt", "class A\n")) as Plan.Skip

        assertThat(whole).isInstanceOf(Plan.Run::class.java)
        assertThat(partial.reason)
            .isEqualTo("rules/build/libs/rules.jar is not a whole jar, as while its build writes it: check the file again once it is built")
    }

    @Test
    fun `a format the sync could not read is the reason Spotless does not run`() {
        val unable = "no repository holds com.example:rules:1.0"

        val reason = skipReason(LIB, format(""""steps": [], "unable": "$unable""""), """{"bytes": "", "local": [], "fetched": []}""")

        assertThat(reason).isEqualTo("the last sync could not read the steps of Spotless's kotlin format: $unable")
    }

    @Test
    fun `a step no synced model holds, and a format read in another encoding, are the reason Spotless does not run`() {
        val there = Files.createTempFile("spotless-lib", ".jar").toString()
        val absent = format(""""steps": [{"name": "ktlint", "state": "absent"}]""")
        val latin = format(""""steps": []""").replace("UTF-8", "ISO-8859-1")

        assertThat(
            skipReason(there, absent, NO_FILES)
        ).isEqualTo("the synced model does not hold the Spotless step absent: run bin/entangle sync")
        assertThat(skipReason(there, latin, NO_FILES))
            .isEqualTo("Spotless reads the files of its kotlin format as ISO-8859-1, and files are read as UTF-8 here")
    }

    @Test
    fun `an installation without the Spotless tool half is the reason Spotless does not run`() {
        val there = Files.createTempFile("spotless-lib", ".jar").toString()
        val engine = synced(there, format(""""steps": [{"name": "ktlint", "state": "held"}]"""), NO_FILES)
        engine.synced.home.tools.resolve("analyzer-spotless-tool.jar").deleteExisting()

        val plan = SpotlessAnalyzer(engine.host).plan(engine.target("src/A.kt", "class A\n"))

        assertThat(assertInstanceOf(Plan.Skip::class.java, plan).reason).isEqualTo("the Spotless tool half is not built")
    }

    @Test
    fun `a format is run with the line ending the build names, and a file only its line endings would change is told so`() {
        val there = Files.createTempFile("spotless-lib", ".jar").toString()
        val steps = """"steps": [{"name": "endWithNewline", "state": "held"}]"""
        val endings =
            listOf("MAC_CLASSIC" to "\r", "WINDOWS" to "\r\n", "UNIX" to "\n").map { (named, _) ->
                val engine = synced(there, format(steps).replace("UNIX", named), NO_FILES)
                val tools = ScriptedTools<SpotlessSettings>(kept = 0)
                tools.reply = { request ->
                    val rewrite = Rewrite(request.content.replace("\n", request.settings.ending), emptyList())
                    ToolReply(ToolOutcome.TOLD, null, emptyList(), emptyList(), rewrite, false)
                }
                val analyzer = SpotlessAnalyzer(SteeredHost(engine.host, SteeredBuild(engine.host.build), tools))
                val verdict = assertInstanceOf(Plan.Run::class.java, analyzer.plan(engine.target("src/A.kt", "class A\n"))).body()
                tools.requests.single().settings.ending to verdict.findings.map { it.message }
            }

        assertThat(endings)
            .containsExactly(
                "\r" to listOf("Spotless would change the line endings of this file"),
                "\r\n" to listOf("Spotless would change the line endings of this file"),
                "\n" to emptyList<String>(),
            )
            .inOrder()
    }

    @Test
    fun `a format whose steps cannot be read fails the run with the tool's reason, and formatting says Spotless was unable`() {
        val there = Files.createTempFile("spotless-lib", ".jar").toString()
        val engine = synced(there, format(""""steps": [{"name": "ktlint", "state": "held"}]"""), NO_FILES)
        val tools = ScriptedTools<SpotlessSettings>(kept = 0)
        tools.reply = { ToolReply(ToolOutcome.UNABLE, "ktlint: no such class", emptyList(), emptyList(), null, false) }
        val analyzer = SpotlessAnalyzer(SteeredHost(engine.host, SteeredBuild(engine.host.build), tools))
        val target = engine.target("src/A.kt", "class A\n")

        val verdict = assertInstanceOf(Plan.Run::class.java, analyzer.plan(target)).body()
        val formatting = assertInstanceOf(Formatting.Unable::class.java, analyzer.format(target))

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("Spotless's kotlin format could not be read: ktlint: no such class")
        assertThat(formatting.reason).isEqualTo("Spotless's kotlin format could not be read: ktlint: no such class")
    }

    @Test
    fun `formatting a file no format covers is not Spotless's, and a file Spotless is skipped for says why it is unable`() {
        val there = Files.createTempFile("spotless-lib", ".jar").toString()
        val engine = synced(there, format(""""steps": [{"name": "ktlint", "state": "absent"}]"""), NO_FILES)
        val analyzer = SpotlessAnalyzer(engine.host)

        val uncovered = analyzer.format(engine.target("docs/A.kt", "class A\n"))
        val skipped = assertInstanceOf(Formatting.Unable::class.java, analyzer.format(engine.target("src/A.kt", "class A\n")))

        assertThat(uncovered).isEqualTo(Formatting.NotCovered)
        assertThat(skipped.reason).isEqualTo("the synced model does not hold the Spotless step absent: run bin/entangle sync")
    }
}
