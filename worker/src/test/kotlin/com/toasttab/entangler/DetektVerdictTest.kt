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
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.tool.CompileError
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.detekt.DetektAnalyzer
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle"}"""
private const val SOURCE = "app/src/main/kotlin/app/A.kt"
private const val CONTENT = "package app\n\nfun two(): Int = lib.Api.two()\n"
private const val REBUILDING = "a build was rewriting the classes this file compiles against: check again once the build has ended"
private const val FIXTURES_TASK = ":app:compileDebugTestFixturesKotlin"

private val fetched: Path = Files.createTempDirectory("fetched").toRealPath()
private val CLI = fetched.resolve("detekt-cli-2.0.0.jar").also { it.writeText("") }

private const val TYPED_APP =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle",
        "compile": {"models": [], "apart": {"from": "debug", "main": {"release": {"lacks": [], "has": []}}}},
        "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["%s"], "tasks": [
            {"name": "detektMain", "typed": true, "checked": true, "sources": [{"path": "app/src/main/kotlin"}]}
        ]}}}"""

private const val COMPILING =
    """"baseline": "app/detekt-baseline.xml", "compiler": {"languageVersion": "2.3", "apiVersion": "2.2", "arguments": ["-Xcontext-parameters"],
        "optIn": ["kotlin.RequiresOptIn"], "explicitApi": "strict", "plugins": ["%s"], "pluginOptions": ["plugin:parcelize:out=<checkout>/app/build"]}, """
private const val BASELINE =
    """<?xml version="1.0" ?>
<SmellBaseline>
<ManuallySuppressedIssues></ManuallySuppressedIssues>
<CurrentIssues>
<ID>MagicNumber:A.kt:${'$'}7</ID>
<ID>MagicNumber:B.kt:${'$'}9</ID>
</CurrentIssues>
</SmellBaseline>
"""

private val UNRESOLVED = CompileError(3, 18, "Unresolved reference 'Api'.", "UNRESOLVED_REFERENCE")
private val MISMATCH = CompileError(5, 1, "Return type mismatch:\n    expected 'Int'.", "RETURN_TYPE_MISMATCH")

/** This classpath as the release variant has it, compiling against [entries] listed as they are now. */
private fun ModuleClasspath.release(entries: List<Path>): ModuleClasspath =
    of("release", entries, ClassListing.of(entries, Instant.now()))

private fun erring(vararg errors: CompileError): ToolReply =
    ToolReply(ToolOutcome.TOLD, null, emptyList(), errors.toList(), null, true)

/**
 * detekt with type resolution over a synced `app` module whose classes are in one directory, with test-controlled tool
 * responses.
 */
private class TypedDetekt(
    app: String = TYPED_APP.format(CLI)
) {
    val engine = SyncedEngine(ROOT_PROJECT, app)
    val root: Path = engine.synced.main
    val classes: Path = root.resolve("app/build/classes").createDirectories()
    var compiled: ModuleClasspath = compiledAgainst(root, "app", listOf(classes), "first").copy(compiled = Long.MAX_VALUE)
        private set
    val build = SteeredBuild(engine.host.build).also { it.usual = compiled }
    val tools = ScriptedTools<DetektSettings>(kept = 2)
    val analyzer = DetektAnalyzer(true, SteeredHost(engine.host, build, tools), tools)

    /** A class of the package `lib` among the module's classes, which the release variant compiles without. */
    fun onlyForDebug() {
        classes.resolve("lib").createDirectories().resolve("Api.class").writeText("")
        read()
        build.variants = mapOf("release" to compiled.release(emptyList()))
    }

    /** Reads what the module compiles against again, as the worker does once a build has changed the module's classes. */
    fun read() {
        compiled = compiledAgainst(root, "app", listOf(classes), "first").copy(compiled = Long.MAX_VALUE)
        build.usual = compiled
    }

    fun run(content: String = CONTENT): Verdict =
        (analyzer.plan(engine.target(SOURCE, content)) as Plan.Run).body()
}

class DetektVerdictTest {
    @Test
    fun `a run whose tool fails after a build rewrote what the module compiles against says to check again once the build has ended`() {
        val detekt = TypedDetekt()
        detekt.tools.reply = {
            detekt.build.usual = detekt.compiled.copy(stamp = "second")
            error("a class changed while it was read")
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `a run whose tool fails after a build deleted classes the module compiles against says to check again`() {
        val detekt = TypedDetekt()
        detekt.tools.reply = {
            detekt.classes.deleteExisting()
            error("a class is gone")
        }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
    }

    @Test
    fun `a run whose tool fails after the module's lint model has gone says to check again`() {
        val detekt = TypedDetekt()
        detekt.tools.reply = {
            detekt.build.usual = null
            error("the model is gone")
        }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo(REBUILDING)
    }

    @Test
    fun `a run that ends well after a build deleted, rewrote or added a class the module compiles against says to check again`() {
        val verdicts =
            RECOMPILES.map { recompile ->
                val detekt = TypedDetekt()
                val nested = compiledPackage(detekt.classes)
                detekt.read()
                detekt.tools.reply = {
                    recompile(nested)
                    told(listOf(ToolFinding("MagicNumber", "This is a magic number.", SOURCE, 3, 18, "Error")))
                }
                detekt.run()
            }

        assertThat(verdicts.map { it.note }.distinct()).containsExactly(REBUILDING)
        assertThat(verdicts.map { it.unsettled }.distinct()).containsExactly(true)
        assertThat(verdicts.flatMap { it.findings }).isEmpty()
    }

    @Test
    fun `a file that compiles for another variant whose classes a build compiled again under the run is to be checked again`() {
        val detekt = TypedDetekt()
        detekt.onlyForDebug()
        val release = detekt.root.resolve("app/build/release")
        val nested = compiledPackage(release)
        detekt.build.variants = mapOf("release" to detekt.compiled.release(listOf(release)))
        detekt.tools.reply = { request ->
            if (request.settings.errorsOnly) {
                RECOMPILES.first()(nested)
            }
            told()
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
    }

    @Test
    fun `a run whose tool fails while the classpath stays as it was planned fails with what the tool threw`() {
        val detekt = TypedDetekt()
        detekt.tools.reply = { error("detekt broke") }

        val failure = assertThrows<IllegalStateException> { detekt.run() }

        assertThat(failure).hasMessageThat().isEqualTo("detekt broke")
    }

    @Test
    fun `compiler errors from a run that a build rewrote the classpath under are not told, and the file is to be checked again`() {
        val detekt = TypedDetekt()
        detekt.tools.reply = {
            detekt.build.usual = detekt.compiled.copy(stamp = "second")
            erring(UNRESOLVED)
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.errors).isEmpty()
    }

    @Test
    fun `a file that does not compile against a steady classpath is degraded, says where its first errors are and what it was compiled against`() {
        val detekt = TypedDetekt()
        detekt.tools.reply = { erring(MISMATCH, UNRESOLVED, UNRESOLVED.copy(line = 9)) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo("3 compiler errors, first at 3:18 Unresolved reference 'Api'.; 5:1 Return type mismatch: expected 'Int'.")
        assertThat(verdict.against).startsWith("${detekt.compiled.origin} debug, 0 of 0 boot and 1 of 1 entries there, stamp ")
        assertThat(verdict.errors.map { "${it.analyzer} ${it.rule} ${it.line}" })
            .containsExactly("kotlin UNRESOLVED_REFERENCE 3", "kotlin RETURN_TYPE_MISMATCH 5", "kotlin UNRESOLVED_REFERENCE 9")
            .inOrder()
        assertThat(verdict.compiler).isEqualTo(verdict.errors)
        assertThat(verdict.doubt).isNull()
        assertThat(verdict.unbuilt).isEmpty()
        assertThat(verdict.unsettled).isFalse()
    }

    @Test
    fun `unresolved names that an unbuilt source set declares say which classes are not built here and the task that builds them`() {
        val detekt = TypedDetekt()
        val fixtures = detekt.root.resolve("app/src/testFixtures/kotlin")
        val shared = detekt.root.resolve("app/src/shared/kotlin")
        val other = detekt.root.resolve("app/src/other/kotlin")
        fixtures.resolve("app").createDirectories().resolve("Fixture.kt").writeText("package app\n\nclass Fixture\n")
        shared.resolve("app").createDirectories().resolve("Helpers.kt").writeText("package app\n\nfun helper(): Int = 1\n")
        other.resolve("app").createDirectories().resolve("Other.kt").writeText("package app\n\nclass Other\n")
        val filed = Unbuilt("app", "debug test fixtures", listOf(fixtures), FIXTURES_TASK, "")
        val declaring = Unbuilt("app", "debug shared classes", listOf(shared), null, "")
        val unrelated = Unbuilt("app", "debug other classes", listOf(other), ":app:compileOther", "")
        detekt.build.usual = detekt.compiled.copy(unbuilt = listOf(filed, declaring, unrelated))
        detekt.tools.reply = {
            erring(
                CompileError(3, 16, "Unresolved reference 'Fixture'.", "UNRESOLVED_REFERENCE"),
                UNRESOLVED.copy(message = "Unresolved reference 'helper'."),
            )
        }

        val verdict = detekt.run("package app\n\nfun made() = Fixture() to helper()\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo(
                "not built here: the debug test fixtures of app ($FIXTURES_TASK builds them), the debug shared classes of app. " +
                    "2 compiler errors, first at 3:16 Unresolved reference 'Fixture'.; 3:18 Unresolved reference 'helper'."
            )
        assertThat(verdict.unbuilt).containsExactly(filed, declaring).inOrder()
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler.map { "${it.line}:${it.column} ${it.rule}: ${it.message}" })
            .containsExactly(
                "3:16 UNRESOLVED_REFERENCE: Unresolved reference 'Fixture'.",
                "3:18 UNRESOLVED_REFERENCE: Unresolved reference 'helper'."
            )
            .inOrder()
        assertThat(verdict.doubt).isEqualTo("classes they name are not built here")
    }

    @Test
    fun `errors that name nothing an unbuilt source set declares are told as the file's own`() {
        val detekt = TypedDetekt()
        val fixtures = detekt.root.resolve("app/src/testFixtures/kotlin")
        fixtures.resolve("app").createDirectories().resolve("Fixture.kt").writeText("package app\n\nclass Fixture\n")
        detekt.build.usual = detekt.compiled.copy(unbuilt = listOf(Unbuilt("app", "debug test fixtures", listOf(fixtures), FIXTURES_TASK, "")))
        detekt.tools.reply = { erring(MISMATCH) }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'.")
        assertThat(verdict.unbuilt).isEmpty()
        assertThat(verdict.errors.map { it.rule }).containsExactly("RETURN_TYPE_MISMATCH")
    }

    @Test
    fun `the first unresolved name no source file accounts for says the build may generate it, in a built source set the build generates for`() {
        val detekt = TypedDetekt()
        val sources = detekt.root.resolve("app/src/main/kotlin")
        sources.resolve("app").createDirectories().resolve("Known.kt").writeText("package app\n\nclass Other\n")
        val set = Unbuilt("app", "debug unit tests", listOf(sources), ":app:compileDebugUnitTestKotlin", "", true)
        detekt.build.usual = detekt.compiled.copy(generates = set)
        detekt.tools.reply = {
            erring(
                CompileError(3, 40, "Unresolved reference 'DaggerOther'.", "UNRESOLVED_REFERENCE"),
                CompileError(3, 26, "Unresolved reference 'DaggerApp'.", "UNRESOLVED_REFERENCE"),
                CompileError(3, 14, "Unresolved reference 'Known'.", "UNRESOLVED_REFERENCE"),
                MISMATCH,
            )
        }

        val verdict = detekt.run("package app\n\nfun made() = Known() to DaggerApp() to DaggerOther()\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        val told =
            "No source file here declares DaggerApp. The build generates sources for the debug unit tests of app: if DaggerApp is one " +
                "it generates, :app:compileDebugUnitTestKotlin makes it, and the file is checked again here once that has run."
        assertThat(verdict.unbuilt).isEmpty()
        assertThat(verdict.note)
            .isEqualTo(
                "4 compiler errors, first at 3:14 Unresolved reference 'Known'.; 3:26 Unresolved reference 'DaggerApp'.; " +
                    "3:40 Unresolved reference 'DaggerOther'. $told"
            )
        assertThat(verdict.errors.map { it.message })
            .containsExactly(
                "Unresolved reference 'Known'.",
                "Unresolved reference 'DaggerApp'. $told",
                "Unresolved reference 'DaggerOther'.",
                "Return type mismatch: expected 'Int'.",
            )
            .inOrder()
    }

    @Test
    fun `an unresolved name is told as it is in a file of another source set than the one the build generates for`() {
        val detekt = TypedDetekt()
        val tests = detekt.root.resolve("app/src/test/kotlin").createDirectories()
        val set = Unbuilt("app", "debug unit tests", listOf(tests), ":app:compileDebugUnitTestKotlin", "", true)
        detekt.build.usual = detekt.compiled.copy(generates = set)
        detekt.tools.reply = { erring(UNRESOLVED) }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 3:18 Unresolved reference 'Api'.")
        assertThat(verdict.errors.map { it.message }).containsExactly("Unresolved reference 'Api'.")
    }

    @Test
    fun `compiler errors are not vouched for as the file's own when no lint model covers its sources`() {
        val detekt = TypedDetekt()
        detekt.build.usual = detekt.compiled.copy(modeled = false)
        detekt.tools.reply = { erring(MISMATCH) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'.")
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler.map { it.rule }).containsExactly("RETURN_TYPE_MISMATCH")
        assertThat(verdict.doubt).isEqualTo("what the file compiles against is not known for certain")
    }

    @Test
    fun `a file that does not parse has its error kept for whoever asks, with no doubt that a build reports it`() {
        val detekt = TypedDetekt()
        detekt.build.usual = detekt.compiled.copy(modeled = false)
        detekt.tools.reply = { erring(CompileError(2, 1, "Expecting a top level declaration", CompileError.SYNTAX)) }

        val verdict = detekt.run()

        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler.map { "${it.line}:${it.column} ${it.rule}" }).containsExactly("2:1 SYNTAX")
        assertThat(verdict.doubt).isNull()
    }

    @Test
    fun `an unresolved name while the build may have code yet to generate is kept for whoever asks, with that as the doubt`() {
        val detekt = TypedDetekt()
        detekt.build.differing = listOf("app/src/main/proto/api.proto")
        detekt.tools.reply = { erring(UNRESOLVED, MISMATCH) }

        val verdict = detekt.run()

        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler.map { it.rule }).containsExactly("UNRESOLVED_REFERENCE", "RETURN_TYPE_MISMATCH").inOrder()
        assertThat(verdict.doubt).isEqualTo("the build may have code yet to generate")
    }

    @Test
    fun `compiler errors are not vouched for as the file's own when classes its module compiles against were never there`() {
        val detekt = TypedDetekt()
        detekt.classes.deleteExisting()
        detekt.read()
        detekt.tools.reply = { erring(MISMATCH) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'.")
        assertThat(verdict.against).startsWith("${detekt.compiled.origin} debug, 0 of 0 boot and 0 of 1 entries there, stamp ")
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.doubt).isEqualTo("the classes it compiles against are missing or were changing")
    }

    @Test
    fun `another variant's errors are left out when classes that variant compiles against are not there`() {
        val detekt = TypedDetekt()
        detekt.onlyForDebug()
        detekt.build.variants = mapOf("release" to detekt.compiled.release(listOf(detekt.root.resolve("app/build/unbuilt"))))
        detekt.tools.reply = { request -> if (request.settings.errorsOnly) erring(UNRESOLVED) else told() }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings).isEmpty()
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false, true).inOrder()
    }

    @Test
    fun `a file that compiles for the usual variant and not for another is told the other variant's errors as findings`() {
        val detekt = TypedDetekt()
        detekt.onlyForDebug()
        val finding = ToolFinding("MagicNumber", "This is a magic number.", SOURCE, 3, 30, "Error")
        detekt.tools.reply = { request -> if (request.settings.errorsOnly) erring(UNRESOLVED) else told(listOf(finding)) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings.map { "${it.analyzer} ${it.rule} ${it.line}: ${it.message}" })
            .containsExactly(
                "kotlin UNRESOLVED_REFERENCE 3: does not compile for release: Unresolved reference 'Api'.",
                "detekt-tr MagicNumber 3: This is a magic number.",
            )
            .inOrder()
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false, true).inOrder()
    }

    @Test
    fun `another variant's errors from a run that a build rewrote its classpath under are left out`() {
        val detekt = TypedDetekt()
        detekt.onlyForDebug()
        detekt.tools.reply = { request ->
            if (request.settings.errorsOnly) {
                detekt.build.variants = mapOf("release" to detekt.compiled.release(listOf(detekt.classes)))
                erring(UNRESOLVED)
            } else {
                told()
            }
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `a run whose tool fails on another variant after a build rewrote that variant's classpath says to check again`() {
        val detekt = TypedDetekt()
        detekt.onlyForDebug()
        detekt.tools.reply = { request ->
            if (request.settings.errorsOnly) {
                detekt.build.variants = mapOf("release" to detekt.compiled.release(listOf(detekt.classes)))
                error("a class changed while it was read")
            }
            told()
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
    }

    @Test
    fun `a run whose tool fails on another variant whose classpath stays as it was planned fails with what the tool threw`() {
        val detekt = TypedDetekt()
        detekt.onlyForDebug()
        detekt.tools.reply = { request -> if (request.settings.errorsOnly) error("detekt broke") else told() }

        val failure = assertThrows<IllegalStateException> { detekt.run() }

        assertThat(failure).hasMessageThat().isEqualTo("detekt broke")
    }

    @Test
    fun `a file that names nothing only the usual variant compiles against is compiled for the usual variant alone`() {
        val detekt = TypedDetekt()
        detekt.onlyForDebug()

        val verdict = detekt.run("package app\n\nfun two(): Int = 2\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false)
    }

    @Test
    fun `detekt is told what the compile task of its sources compiles with, and its baseline's entries for the file`() {
        val plugin = fetched.resolve("parcelize.jar").also { it.writeText("") }
        val gone = fetched.resolve("gone.jar")
        val compiling = { jar: Path -> TYPED_APP.format(CLI).replace(""""sources":""", COMPILING.format(jar) + """"sources":""") }
        val detekt = TypedDetekt(compiling(plugin))
        val lacking = TypedDetekt(compiling(gone))
        detekt.root.resolve("app/detekt-baseline.xml").writeText(BASELINE)

        val verdicts = listOf(detekt.run(), lacking.run())

        val settings = detekt.tools.requests.single().settings
        val compiler = settings.compiler
        val slice = Path.of(checkNotNull(settings.baseline)).readText()
        assertThat(verdicts.map { it.outcome }).containsExactly(Outcome.OK, Outcome.OK)
        assertThat(compiler.languageVersion to compiler.apiVersion).isEqualTo("2.3" to "2.2")
        assertThat(compiler.arguments)
            .containsExactly("-Xcontext-parameters", "-opt-in", "kotlin.RequiresOptIn", "-Xexplicit-api=strict")
            .inOrder()
        assertThat(compiler.plugins).containsExactly(plugin.toString())
        assertThat(compiler.pluginOptions).containsExactly("plugin:parcelize:out=${detekt.root}/app/build")
        assertThat(compiler.pluginsWhole).isTrue()
        assertThat(lacking.tools.requests.single().settings.compiler.pluginsWhole).isFalse()
        assertThat(slice).contains("<ID>MagicNumber:A.kt:$7</ID>")
        assertThat(slice).doesNotContain("B.kt")
        assertThat(lacking.tools.requests.single().settings.baseline).isNull()
    }

    @Test
    fun `the compiler sessions the tool half keeps are trimmed, released and counted through the analyzer once a run has made one`() {
        val detekt = TypedDetekt()

        val before = detekt.analyzer.release(listOf("unused"))
        detekt.run()
        detekt.analyzer.trim(Duration.ofMinutes(5))
        val closed = detekt.analyzer.release(listOf("one", "two"))

        assertThat(before).isEqualTo(0)
        assertThat(detekt.tools.trimmed).containsExactly(Duration.ofMinutes(5))
        assertThat(closed).isEqualTo(2)
        assertThat(detekt.tools.released).containsExactly(listOf("one", "two"))
        assertThat(detekt.analyzer.kept()).isEqualTo("2 sessions")
    }
}
