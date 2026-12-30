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
import com.toasttab.entangler.analyzer.api.LintOptions
import com.toasttab.entangler.analyzer.api.ManifestFacts
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.REBUILDING
import com.toasttab.entangler.analyzer.api.SourceFacts
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.lint.LintAnalyzer
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val SOURCE = "app/src/main/kotlin/app/A.kt"
private const val CONTENT = "package app\n\nclass A\n"
private const val CHECKS = "rules/build/libs/checks.jar"
private const val BASE = "app/src/main/kotlin/app/Base.kt"
private const val BASE_CONTENT = "package app\n\nopen class Base\n"
private const val MISSING_CLASS = "Class referenced in the layout file, `%s`, was not found in the project or the libraries"
private const val BASELINE =
    """<?xml version="1.0" encoding="UTF-8"?>
<issues format="6" by="lint 8.13.0">
    <issue id="NewApi" message="in A">
        <location file="src/main/kotlin/app/A.kt" line="3"/>
    </issue>
    <issue id="NewApi" message="in B">
        <location file="src/main/kotlin/app/B.kt" line="3"/>
    </issue>
</issues>
"""

private val fetched: Path = Files.createTempDirectory("fetched").toRealPath()
private val LINT_JAR = fetched.resolve("lint-gradle-32.5.1.jar").also { it.writeText("") }
private val GROOVY_JAR = fetched.resolve("groovy-4.0.jar").also { it.writeText("") }

/** A sync report for the project at [dir], with [lint] providing lint data other than its runtime jars. */
private fun project(path: String, dir: String, lint: String = "", compile: String = """"models": []"""): String =
    """{"path": "$path", "dir": "$dir", "compile": {$compile}, "sections": {"lint": {"agp": "9.5.1", "classpath": ["$LINT_JAR"]$lint}}}"""

/** Lint over a synced `app` module and a root project that also runs lint, with test-controlled tool responses. */
private class Linted(
    lint: String = "",
    compile: String = """"models": []"""
) {
    val engine = SyncedEngine(project(":", ""), project(":app", "app", lint, compile))
    val root: Path = engine.synced.main
    var compiled: ModuleClasspath = compiledAgainst(root, "app", emptyList(), "first")
    val build = SteeredBuild(engine.host.build)
    val tools = ScriptedTools<LintSettings>(kept = 1)
    val host = SteeredHost(engine.host, build, tools)
    val analyzer = LintAnalyzer(host)

    fun plan(relPath: String): Plan =
        analyzer.plan(engine.target(relPath, CONTENT))

    fun skipped(relPath: String): String =
        (plan(relPath) as Plan.Skip).reason

    /** Lint's result for the Kotlin file once the module's sources have a classpath. */
    fun run(): Verdict {
        build.usual = compiled
        return (plan(SOURCE) as Plan.Run).body()
    }
}

private fun finding(rule: String, line: Int, severity: String, file: String = SOURCE): ToolFinding =
    ToolFinding(rule, "$rule at $line", file, line, 1, severity)

class LintVerdictTest {
    @Test
    fun `lint does not cover a file that is no Kotlin, project script or resource file, nor one outside every project that runs lint`() {
        val lint = Linted()
        val bare = SyncedEngine("""{"path": ":", "dir": ""}""", """{"path": ":app", "dir": "app"}""")

        assertThat(lint.plan("app/README.md")).isEqualTo(Plan.NotApplicable)
        assertThat(lint.plan("app/gradle/build.gradle.kts")).isEqualTo(Plan.NotApplicable)
        assertThat(LintAnalyzer(bare.host).plan(bare.target(SOURCE, CONTENT))).isEqualTo(Plan.NotApplicable)
    }

    @Test
    fun `lint is skipped for a check the build names that is no jar, or that no worktree has built, and says which`() {
        val listed = Linted(""", "checks": ["rules/checks.txt"]""")
        val unbuilt = Linted(""", "checks": ["$CHECKS"]""")

        assertThat(listed.skipped(SOURCE)).isEqualTo("lint check rules/checks.txt is not one this tool fetches")
        assertThat(unbuilt.skipped(SOURCE)).isEqualTo("no worktree has built $CHECKS (the sync named no task that builds it)")
    }

    @Test
    fun `lint is given a copy of a check the build made, named by what it holds, and is skipped while that jar is not whole`() {
        val lint = Linted(""", "checks": ["$CHECKS"]""")
        val jar = jarOf(fetched.resolve("built-checks.jar"), "a check")
        lint.build.built = mapOf(CHECKS to jar)
        var project = ""
        lint.tools.reply = { request ->
            project = request.settings.args.let { Path.of(it[it.indexOf("--project") + 1]).readText() }
            told()
        }

        val verdict = lint.run()
        val given = Path.of(project.substringAfter("<lint-checks jar=\"").substringBefore('"'))
        jar.writeBytes(jar.readBytes().let { it.copyOf(it.size / 2) })
        val skipped = lint.skipped(SOURCE)

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(given).isNotEqualTo(jar)
        assertThat(given.name).isEqualTo("${sha256(given.readBytes())}.jar")
        assertThat(skipped).isEqualTo("$CHECKS is not a whole jar, as while its build writes it: check the file again once it is built")
    }

    @Test
    fun `a script or resource file is skipped in the root project, and in a module no worktree has built a lint model for`() {
        val lint = Linted()

        assertThat(lint.skipped("build.gradle.kts")).isEqualTo("the files of the root project are not ones lint is run on here")
        val unnamed = "no worktree has built a lint model for app (the sync named no task that writes one)"
        val named = Linted(compile = """"models": [], "writers": ["generateDebugLintModel"]""").plan("app/build.gradle.kts") as Plan.Skip

        assertThat(lint.skipped("app/build.gradle.kts")).isEqualTo(unnamed)
        assertThat(lint.skipped("app/src/main/res/values/strings.xml")).isEqualTo(unnamed)
        assertThat(named.reason).isEqualTo("no worktree has built a lint model for app (:app:generateDebugLintModel writes it)")
        assertThat(named.tasks).containsExactly(":app:generateDebugLintModel")
    }

    @Test
    fun `a Groovy build script is skipped until a sync reports the Groovy the build runs on, and then read with it`() {
        val unreported = Linted()
        val reported = Linted(""", "groovy": ["$GROOVY_JAR"]""")
        reported.build.usual = reported.compiled

        assertThat(unreported.skipped("app/build.gradle"))
            .isEqualTo("which Groovy the build runs on is not known until the build is synced again")
        assertThat(reported.plan("app/build.gradle")).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `a Kotlin file is not covered where the build's lint options leave its kind of sources out`() {
        val lint = Linted()
        val ignoring =
            LintOptions(
                emptyList(),
                warningsAsErrors = false,
                checkTestSources = false,
                severities = emptyMap(),
                ignoreTestSources = true,
                ignoreTestFixtures = true,
            )
        val tests = lint.compiled.copy(lint = ignoring, facts = sourcesOfKind(SourceKind.UNIT_TESTS))
        val fixtures = lint.compiled.copy(lint = ignoring, facts = sourcesOfKind(SourceKind.TEST_FIXTURES))

        lint.build.usual = tests
        val unit = lint.plan(SOURCE)
        lint.build.usual = fixtures
        val fixture = lint.plan(SOURCE)
        lint.build.usual = lint.compiled.copy(lint = ignoring)
        val main = lint.plan(SOURCE)

        assertThat(unit).isEqualTo(Plan.NotApplicable)
        assertThat(fixture).isEqualTo(Plan.NotApplicable)
        assertThat(main).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `a file is told the errors lint finds at a line of it, and none about the run, of lower severity or in another file`() {
        val lint = Linted()
        lint.tools.reply = { request ->
            val file = request.path
            val found =
                listOf(
                    finding("NewApi", 3, "Error", file),
                    finding("StopShip", 2, "Fatal", file),
                    finding("UnusedResources", 3, "Warning", file),
                    finding("LintBaseline", 1, "Error", file),
                    finding("MissingTranslation", 0, "Error", file),
                    finding("NewApi", 7, "Error", "${request.checkout}/app/src/main/kotlin/app/B.kt"),
                )
            told(found, "2 checks need the whole module")
        }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings.map { "${it.analyzer} ${it.rule} ${it.line}" }).containsExactly("lint NewApi 3", "lint StopShip 2").inOrder()
        assertThat(verdict.note).isEqualTo("2 checks need the whole module")
        assertThat(verdict.cold).isTrue()
    }

    @Test
    fun `a run in which lint could not work fails with lint's reason`() {
        val lint = Linted()
        lint.tools.reply = { ToolReply(ToolOutcome.UNABLE, "lint could not read its project", emptyList(), emptyList(), null, false) }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("lint could not read its project")
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `a run that fails after a build rewrote or deleted what the module compiles against says to check again`() {
        val failing = Linted()
        failing.tools.reply = {
            failing.build.usual = failing.compiled.copy(stamp = "second")
            error("a class changed while it was read")
        }
        val jar = fetched.resolve("classes.jar").also { it.writeText("") }
        val missing = Linted()
        missing.compiled = compiledAgainst(missing.root, "app", listOf(jar), "first")
        missing.tools.reply = { request ->
            jar.deleteExisting()
            told(listOf(ToolFinding("LintError", "$jar does not exist", request.path, 0, 0, "Error")))
        }
        val unable = Linted()
        unable.tools.reply = {
            unable.build.usual = null
            ToolReply(ToolOutcome.UNABLE, "lint could not read its project", emptyList(), emptyList(), null, false)
        }

        val verdicts = listOf(failing.run(), missing.run(), unable.run())

        assertThat(verdicts.map { it.note }.distinct())
            .containsExactly("a build was rewriting the classes this file compiles against: check again once the build has ended")
        assertThat(verdicts.map { it.unsettled }.distinct()).containsExactly(true)
        assertThat(verdicts.flatMap { it.findings }).isEmpty()
    }

    @Test
    fun `a run that ends well tells what lint found, though a build rewrote what the module compiles against meanwhile`() {
        val lint = Linted()
        lint.tools.reply = { request ->
            lint.build.usual = lint.compiled.copy(stamp = "second")
            told(listOf(finding("NewApi", 3, "Error", request.path)))
        }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings.map { it.rule }).containsExactly("NewApi")
    }

    @Test
    fun `a run that ends well after a build deleted, rewrote or added a class the module compiles against says to check again, and then tells what lint finds`() {
        val verdicts =
            RECOMPILES.map { recompile ->
                val lint = Linted()
                val classes = lint.root.resolve("app/build/classes")
                val nested = compiledPackage(classes)
                lint.compiled = compiledAgainst(lint.root, "app", listOf(classes), "first")
                lint.tools.reply = { request ->
                    recompile(nested)
                    told(listOf(finding("NewApi", 3, "Error", request.path)))
                }
                val during = lint.run()
                lint.compiled = compiledAgainst(lint.root, "app", listOf(classes), "first")
                lint.tools.reply = { request -> told(listOf(finding("NewApi", 3, "Error", request.path))) }
                during to lint.run()
            }

        assertThat(verdicts.map { (during, _) -> during }.distinct()).containsExactly(REBUILDING)
        assertThat(verdicts.map { (_, after) -> after.outcome }.distinct()).containsExactly(Outcome.OK)
        assertThat(verdicts.flatMap { (_, after) -> after.findings.map { it.rule } }.distinct()).containsExactly("NewApi")
    }

    @Test
    fun `a resource file whose classes a build compiled again under the run is to be checked again, and a build script is told what lint found`() {
        val lint = Linted(""", "groovy": ["$GROOVY_JAR"]""")
        val classes = lint.root.resolve("app/build/classes")
        val nested = compiledPackage(classes)
        lint.build.usual = compiledAgainst(lint.root, "app", listOf(classes), "first")
        val resource = lint.plan("app/src/main/res/values/strings.xml") as Plan.Run
        val script = lint.plan("app/build.gradle") as Plan.Run
        lint.tools.reply = {
            RECOMPILES[lint.tools.requests.size - 1](nested)
            told()
        }

        assertThat(resource.body()).isEqualTo(REBUILDING)
        assertThat(script.body().outcome).isEqualTo(Outcome.OK)
    }

    @Test
    fun `a run whose tool fails while what the module compiles against stays as it was fails with the tool's failure`() {
        val lint = Linted()
        lint.tools.reply = { error("lint broke") }

        val failure = assertThrows<IllegalStateException> { lint.run() }

        assertThat(failure).hasMessageThat().isEqualTo("lint broke")
    }

    @Test
    fun `a run in which lint reports an error of its own fails with that error and tells none of its findings`() {
        val lint = Linted()
        lint.tools.reply = { request ->
            val own = ToolFinding("LintError", "Unexpected failure during lint analysis", request.path, 0, 0, "Error")
            told(listOf(finding("NewApi", 3, "Error", request.path), own), reused = true)
        }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("Unexpected failure during lint analysis")
        assertThat(verdict.findings).isEmpty()
        assertThat(verdict.cold).isFalse()
    }

    @Test
    fun `a run in which lint cannot tell is degraded with lint's reason and tells none of its findings`() {
        val lint = Linted()
        lint.tools.reply = { request ->
            val found = listOf(finding("NewApi", 3, "Error", request.path))
            ToolReply(ToolOutcome.UNSURE, "the merged manifest may be out of date", found, emptyList(), null, true)
        }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note).isEqualTo("the merged manifest may be out of date")
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `a file linted for several variants is told each finding once, and the first run that did not come out whole stands for all`() {
        val lint = Linted()
        lint.build.asked = listOf(lint.compiled.copy(variant = "debug"), lint.compiled.copy(variant = "release", stamp = "second"))
        lint.build.usual = lint.compiled
        val body = (lint.plan(SOURCE) as Plan.Run).body
        lint.tools.reply = { request -> told(listOf(finding("NewApi", 3, "Error", request.path))) }

        val whole = body()
        lint.tools.reply = { request ->
            if (request.environment == lint.tools.requests[1].environment) {
                ToolReply(ToolOutcome.UNABLE, "lint could not read its project", emptyList(), emptyList(), null, false)
            } else {
                told(listOf(finding("NewApi", 3, "Error", request.path)))
            }
        }
        val broken = body()

        assertThat(whole.findings.map { it.rule }).containsExactly("NewApi")
        assertThat(lint.tools.requests.map { it.environment }.distinct()).hasSize(2)
        assertThat(broken.outcome).isEqualTo(Outcome.FAILED)
        assertThat(broken.note).isEqualTo("lint could not read its project")
    }

    @Test
    fun `lint is given the build's configuration where its tree holds it, and the build's lint options as arguments`() {
        val lint = Linted(""", "config": "config/lint.xml"""")
        lint.root.resolve("config").createDirectories().resolve("lint.xml").writeText("<lint/>\n")
        val options =
            LintOptions(
                listOf("Typos"),
                warningsAsErrors = true,
                checkTestSources = false,
                severities = mapOf("StopShip" to "IGNORE", "NewApi" to "FATAL", "Range" to "WARNING"),
                ignoreTestSources = false,
                ignoreTestFixtures = false,
            )
        lint.build.usual = lint.compiled.copy(lint = options)
        var config: String? = null
        var args = emptyList<String>()
        lint.tools.reply = { request ->
            args = request.settings.args
            config = Path.of(args[args.indexOf("--config") + 1]).takeIf { it.endsWith("config/lint.xml") }?.readText()
            told()
        }

        val verdict = (lint.plan(SOURCE) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(config).isEqualTo("<lint/>\n")
        assertThat(args.joinToString(" ")).contains("--disable Typos,StopShip --fatal NewApi --warning Range -Werror")
    }

    @Test
    fun `lint is told an Android module's SDK, what it compiles against, its manifest and its baseline's entries for the file, and that a test is one`() {
        val lint = Linted(""", "baseline": "app/lint-baseline.xml"""")
        lint.root.resolve("app/lint-baseline.xml").writeText(BASELINE)
        val sdk = fetched.resolve("sdk")
        val manifest = ManifestFacts("com.example.app", "26", "36", null, lint.root, emptyList())
        lint.build.usual =
            lint.compiled.copy(
                android = true,
                library = true,
                test = true,
                boot = listOf(sdk.resolve("platforms/android-36/android.jar")),
                compileTarget = "android-36",
                manifest = manifest,
            )
        var project = ""
        var given = ""
        var slice = ""
        lint.tools.reply = { request ->
            val args = request.settings.args
            project = Path.of(args[args.indexOf("--project") + 1]).readText()
            given = Path.of(project.substringAfter("<merged-manifest file=\"").substringBefore('"')).readText()
            slice = Path.of(args[args.indexOf("--baseline") + 1]).readText()
            told()
        }

        val verdict = (lint.plan(SOURCE) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(project).contains("<sdk dir=\"$sdk\"/>")
        assertThat(project).contains("<module name=\"app\" android=\"true\" library=\"true\" compute_source_roots=\"false\"")
        assertThat(project).contains(" compile-sdk-version=\"android-36\">\n<src file=")
        assertThat(project).containsMatch("<src file=\"[^\"]*/$SOURCE\" test=\"true\"/>")
        assertThat(project.substringAfter("<manifest file=\"").substringBefore('"')).endsWith("app/AndroidManifest.xml")
        assertThat(given).contains("package=\"com.example.app\"")
        assertThat(given).contains("android:minSdkVersion=\"26\"")
        assertThat(slice).contains("message=\"in A\"")
        assertThat(slice).doesNotContain("message=\"in B\"")
    }

    @Test
    fun `a resource file is given to lint with the module's other resources, and a class it names is not missing when the module's sources declare it`() {
        val lint = Linted()
        val layout = "app/src/main/res/layout/screen.xml"
        listOf(layout, "app/src/main/res/values/ids.xml", "app/src/main/kotlin/com/example/Dial.kt").forEach {
            lint.root.resolve(it).apply { parent.createDirectories() }.writeText("<merge/>\n")
        }
        lint.build.usual = lint.compiled
        var project = ""
        var every = false
        lint.tools.reply = { request ->
            project = request.settings.args.let { Path.of(it[it.indexOf("--project") + 1]).readText() }
            every = request.settings.everyResource
            told(
                listOf(
                    ToolFinding("MissingClass", MISSING_CLASS.format("com.example.Dial"), request.path, 2, 5, "Error"),
                    ToolFinding("MissingClass", MISSING_CLASS.format("com.example.Gone"), request.path, 3, 5, "Error"),
                )
            )
        }

        val verdict = (lint.plan(layout) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings.map { it.message }).containsExactly(MISSING_CLASS.format("com.example.Gone"))
        assertThat(Regex("<resource file=\"[^\"]*/(app/[^\"]*)\"/>").findAll(project).map { it.groupValues[1] }.toList())
            .containsExactly(layout, "app/src/main/res/values/ids.xml")
            .inOrder()
        assertThat(project).doesNotContain("<src file=")
        assertThat(every).isTrue()
    }

    @Test
    fun `a resource file's run in which lint could not work fails with lint's reason, though a build rewrote the module's classes meanwhile`() {
        val lint = Linted()
        val layout = "app/src/main/res/layout/screen.xml"
        lint.root.resolve(layout).apply { parent.createDirectories() }.writeText("<merge/>\n")
        lint.build.usual = lint.compiled
        lint.tools.reply = {
            lint.build.usual = lint.compiled.copy(stamp = "second")
            ToolReply(ToolOutcome.UNABLE, "lint could not read its project", emptyList(), emptyList(), null, false)
        }

        val verdict = (lint.plan(layout) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("lint could not read its project")
        assertThat(verdict.unsettled).isFalse()
    }

    @Test
    fun `a Kotlin file is given to lint with the module's files it names, and with a name for what the module's XML resources hold`() {
        fun given(strings: String): LintSettings {
            val lint = Linted()
            val resources = lint.root.resolve("app/src/main/res")
            resources.resolve("values/strings.xml").apply { parent.createDirectories() }.writeText(strings)
            lint.root.resolve(BASE).apply { parent.createDirectories() }.writeText(BASE_CONTENT)
            val facts = SourceFacts(SourceKind.MAIN, listOf(resources), emptyList(), null, emptyList(), TestFolders.NONE, emptyList())
            lint.build.usual = lint.compiled.copy(facts = facts)
            val verdict = (lint.analyzer.plan(lint.engine.target(SOURCE, "package app\n\nclass A : Base()\n")) as Plan.Run).body()
            assertThat(verdict.outcome).isEqualTo(Outcome.OK)
            return lint.tools.requests.single().settings
        }

        val empty = given("<resources/>\n")
        val titled = given("<resources><string name=\"title\">Title</string></resources>\n")

        assertThat(empty.beside.map { it.path.substringAfter("/repo/") to it.content }).containsExactly(BASE to BASE_CONTENT)
        assertThat(empty.resources.single()).endsWith("app/src/main/res")
        assertThat(empty.resourcesStamp).isNotEmpty()
        assertThat(titled.resourcesStamp).isNotEqualTo(empty.resourcesStamp)
    }

    @Test
    fun `the compiler sessions and trees lint keeps are trimmed and released through the analyzer once a run has made one`() {
        val lint = Linted()

        val before = lint.analyzer.release(listOf("unused"))
        lint.run()
        lint.analyzer.trim(Duration.ofMinutes(5))
        val closed = lint.analyzer.release(listOf("one", "two"))

        assertThat(before).isEqualTo(0)
        assertThat(lint.tools.trimmed).containsExactly(Duration.ofMinutes(5))
        assertThat(lint.host.trims).isEqualTo(1)
        assertThat(closed).isEqualTo(1)
        assertThat(lint.tools.released).containsExactly(listOf("one", "two"))
        assertThat(lint.host.released).containsExactly("unused", "one", "two").inOrder()
        assertThat(lint.analyzer.kept()).isEqualTo("1 sessions")
    }
}
