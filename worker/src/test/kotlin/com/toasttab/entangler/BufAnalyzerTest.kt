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
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Printed
import com.toasttab.entangler.analyzer.api.Processes
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.buf.BufAnalyzer
import com.toasttab.entangler.analyzer.spotless.SpotlessAnalyzer
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.writeText

private val PROJECTS = listOf("service", "local", "schema")

private val repository: ProtobufRepository by lazy { protobufRepository }
private val analyzer: BufAnalyzer by lazy { BufAnalyzer(repository.host) }

private fun analysis(relPath: String, content: String, checkout: Worktree = repository.worktree): Verdict =
    assertInstanceOf(Plan.Run::class.java, analyzer.plan(repository.target(relPath, content, checkout))).body()

private fun findings(relPath: String, content: String): List<Finding> =
    analysis(relPath, content).also { assertWithMessage(it.note).that(it.outcome).isEqualTo(Outcome.OK) }.findings

/** The protobuf of the project named [name] with the body of its message on one line, which is not how buf formats it. */
private fun unformatted(name: String, message: String = "Item"): String =
    protobuf(name, message).replace("message $message {\n  string name = 1;\n}", "message  $message {   string name=1; }")

private const val PROTO_FILE = "app/item.proto"
private val fetchedBuf: Path = Files.createTempFile("buf", ".exe")

/** A build whose `app` project runs buf from [exe] with [more] as what else its sync reported, over a host that runs commands as [ran] says. */
private class Scripted(
    exe: Path,
    more: String,
    ran: (List<String>) -> Printed
) {
    private val app = """{"path": ":app", "dir": "app", "sections": {"buf": {"dir": "app", "exe": "$exe"$more}}}"""
    private val engine = SyncedEngine("""{"path": ":", "dir": ""}""", app)
    private val host =
        object : Host by engine.host {
            override val processes =
                object : Processes by engine.host.processes {
                    override fun run(command: List<String>, directory: Path, input: ByteArray, limit: Duration): Printed =
                        ran(command)
                }
        }
    private val target = engine.target(PROTO_FILE, "syntax = \"proto3\";\n")
    val analyzer = BufAnalyzer(host)

    fun plan(): Plan =
        analyzer.plan(target)

    fun format(): Formatting =
        analyzer.format(target)
}

private fun ended(exit: Int, errors: String): Printed =
    Printed(exit, ByteArray(0), errors)

class BufAnalyzerTest {
    @Test
    fun `buf is skipped when the executable Gradle fetched is gone, or the configuration the build names, and says to sync`() {
        val gone = Scripted(fetchedBuf.resolveSibling("gone.exe"), "") { ended(0, "") }.plan()
        val unconfigured = Scripted(fetchedBuf, """, "config": "config/buf.yaml"""") { ended(0, "") }.plan()

        assertThat(assertInstanceOf(Plan.Skip::class.java, gone).reason).isEqualTo("the buf that Gradle fetched is gone: run bin/entangle sync")
        assertThat(assertInstanceOf(Plan.Skip::class.java, unconfigured).reason).isEqualTo("config/buf.yaml is gone: run bin/entangle sync")
    }

    @Test
    fun `a buf that does not finish in time, or ends in an error, fails the run and says what happened`() {
        val slow = Scripted(fetchedBuf, "") { ended(TIMED_OUT, "") }
        val broken = Scripted(fetchedBuf, "") { ended(1, "\nFailure: no .proto files were targeted\nmore\n") }
        val silent = Scripted(fetchedBuf, "") { ended(3, "") }

        val notes = listOf(slow, broken, silent).map { assertInstanceOf(Plan.Run::class.java, it.plan()).body() }

        assertThat(notes.map { it.outcome }.distinct()).containsExactly(Outcome.FAILED)
        assertThat(notes.map { it.note })
            .containsExactly(
                "buf lint could not run: buf did not finish in 60 s",
                "buf lint could not run: Failure: no .proto files were targeted",
                "buf lint could not run: exit 3",
            )
            .inOrder()
    }

    @Test
    fun `a buf that lints and then cannot format fails the run, and formatting says buf was unable`() {
        val formats = Scripted(fetchedBuf, """, "format": true""") { command -> if ("format" in command) ended(TIMED_OUT, "") else ended(0, "") }

        val verdict = assertInstanceOf(Plan.Run::class.java, formats.plan()).body()
        val formatting = assertInstanceOf(Formatting.Unable::class.java, formats.format())

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("buf format could not run: buf did not finish in 60 s")
        assertThat(formatting.reason).isEqualTo("buf could not format the file: buf did not finish in 60 s")
    }

    @Test
    fun `protobuf that follows the build's buf configuration is clean, however the project runs buf`() {
        for (name in PROJECTS) {
            assertWithMessage(name).that(findings(repository.item(name), protobuf(name))).isEmpty()
        }
    }

    @Test
    fun `what buf lint reports about the content comes back under buf's rule, where buf places it`() {
        for (name in PROJECTS) {
            val reported = findings(repository.item(name), protobuf(name).replace("message Item", "message item"))

            assertWithMessage(name)
                .that(reported)
                .containsExactly(Finding("buf", "MESSAGE_PASCAL_CASE", "Message name \"item\" should be PascalCase, such as \"Item\".", 5, 9))
        }
    }

    @Test
    fun `only protobuf in a directory the build lints is buf's`() {
        assertThat(analyzer.plan(repository.target("$EXTRACTED/acme/shared/v1/shared.proto", protobuf("shared", "Shared"))))
            .isEqualTo(Plan.NotApplicable)
        assertThat(analyzer.plan(repository.target("service/build.gradle", "plugins {}\n"))).isEqualTo(Plan.NotApplicable)
        assertThat(analyzer.plan(repository.target("unbuilt/acme/unbuilt/v1/item.proto", protobuf("unbuilt")))).isEqualTo(Plan.NotApplicable)
    }

    @Test
    fun `content that buf cannot compile is reported as buf reports it`() {
        val reported = findings(repository.item("schema"), protobuf("schema").replace("string name = 1;", "string name = 1"))

        assertThat(reported.map { it.rule }).containsExactly("COMPILE")
        assertThat(reported.single().line).isEqualTo(7)
    }

    @Test
    fun `an import is read from where a build extracted the protobuf of the project's dependencies`() {
        val importing =
            protobuf("service")
                .replace("message Item {\n", "import \"acme/shared/v1/shared.proto\";\n\nmessage Item {\n  acme.shared.v1.Shared shared = 2;\n")

        assertThat(findings(repository.item("service"), importing)).isEmpty()
    }

    @Test
    fun `an import that fails while no worktree has extracted the dependencies' protobuf is not held against the file`() {
        val importing =
            protobuf("local")
                .replace("message Item {\n", "import \"acme/shared/v1/shared.proto\";\n\nmessage Item {\n  acme.shared.v1.Shared shared = 2;\n")
        val degraded = analysis(repository.item("local"), importing)

        assertThat(degraded.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(degraded.findings).isEmpty()
        assertThat(degraded.note).startsWith("no worktree has built ")
        assertThat(degraded.note).contains("local/build/extracted-include-protos/main")
    }

    @Test
    fun `a project whose build has buf check the format gets the first line buf would rewrite`() {
        for (name in listOf("local", "schema")) {
            val reported = findings(repository.item(name), unformatted(name))

            assertWithMessage(name)
                .that(reported)
                .containsExactly(
                    Finding("buf", "format", "buf would rewrite this file, starting at this line, which would read: message Item {", 5, 0)
                )
        }
    }

    @Test
    fun `a project whose build leaves the format to Spotless gets it from Spotless, whose buf step reads the content and not the file`() {
        val item = repository.item("service")
        val content = unformatted("service", "Other")
        val checked = assertInstanceOf(Plan.Run::class.java, SpotlessAnalyzer(repository.host).plan(repository.target(item, content))).body()

        assertThat(findings(item, content)).isEmpty()
        assertWithMessage(checked.note).that(checked.outcome).isEqualTo(Outcome.OK)
        assertThat(checked.findings)
            .containsExactly(
                Finding(
                    "spotless",
                    "format",
                    "Spotless's buf would rewrite this file, starting at this line, which would read: message Other {",
                    5,
                    0
                )
            )
    }

    @Test
    fun `Spotless's buf step finds nothing to rewrite in formatted content, whatever the file on disk holds`() {
        val linked = repository.linked()
        val item = repository.item("service")
        linked.root.resolve(item).writeText(unformatted("service", "Other"))
        val checked =
            assertInstanceOf(Plan.Run::class.java, SpotlessAnalyzer(repository.host).plan(repository.target(item, protobuf("service"), linked)))
                .body()

        assertWithMessage(checked.note).that(checked.outcome).isEqualTo(Outcome.OK)
        assertThat(checked.findings).isEmpty()
    }

    @Test
    fun `formatting rewrites the content as buf does where the build has buf format, and is left to Spotless where it does not`() {
        val service = repository.target(repository.item("service"), unformatted("service", "Other"))
        val formatted = analyzer.format(repository.target(repository.item("schema"), unformatted("schema")))
        val bySpotless = SpotlessAnalyzer(repository.host).format(service)

        assertThat(assertInstanceOf(Formatting.Done::class.java, formatted).content).isEqualTo(protobuf("schema"))
        assertThat(analyzer.format(service)).isEqualTo(Formatting.NotCovered)
        assertThat(assertInstanceOf(Formatting.Done::class.java, bySpotless).content).isEqualTo(protobuf("service", "Other"))
    }

    @Test
    fun `content buf cannot format says why`() {
        val broken = analyzer.format(repository.target(repository.item("schema"), "syntax = \"proto3\";\nmessage {\n"))

        assertThat(assertInstanceOf(Formatting.Unable::class.java, broken).reason).startsWith("buf could not format the file: ")
    }

    @Test
    fun `protobuf that buf lints and then cannot format is not passed as checked`() {
        val buf = Files.createTempFile("buf", ".sh")
        buf.writeText("#!/bin/sh\ncat > /dev/null\n[ \"${'$'}1\" = lint ] || { echo 'no formatter here' >&2; exit 1; }\n")
        val engine =
            SyncedEngine(
                """{"path": ":", "dir": "", "script": "build.gradle"}""",
                """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sections": {"buf": {"dir": "app", "exe": "$buf", "format": true}}}"""
            )
        val plan = BufAnalyzer(engine.host).plan(engine.target("app/src/main/proto/item.proto", "syntax = \"proto3\";\n"))

        val verdict = assertInstanceOf(Plan.Run::class.java, plan).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).contains("no formatter here")
    }

    @Test
    fun `a buf configuration that the build made its workspace from waits for a sync once it changes`() {
        val linked = repository.linked()
        linked.root.resolve("local/buf.yaml").writeText(STANDARD_RULES.replace("STANDARD", "MINIMAL"))
        val plan = analyzer.plan(repository.target(repository.item("local"), protobuf("local"), linked))

        assertThat(assertInstanceOf(Plan.Skip::class.java, plan).reason).startsWith("local/buf.yaml changed since the build was synced")
    }

    @Test
    fun `a project with the buf plugin alone is linted under the configuration its checkout has now`() {
        val linked = repository.linked()
        linked.root.resolve("schema/buf.yaml").writeText("version: v2\nlint:\n  use:\n    - MINIMAL\n")
        val lowercase = protobuf("schema").replace("message Item", "message item")

        assertThat(analysis(repository.item("schema"), lowercase, linked).findings).isEmpty()
        assertThat(findings(repository.item("schema"), lowercase).map { it.rule }).containsExactly("MESSAGE_PASCAL_CASE")
    }
}
