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

package com.toasttab.entangler.regression

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.log.LoggedEvent
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.InstantSource
import kotlin.io.path.writeText

private const val STARTED = """{"type":"system","session_id":"session-1"}"""
private const val HEARD = """{"event": "PostToolUse", "tool": "Bash"}"""
private val PASSING =
    """
    app/src/main/kotlin/com/example/todo/EntanglerRegression.kt
      lint       OK        81.3 ms
      detekt-tr  OK        40.0 ms
      detekt     OK        cached
      spotless   OK        2.0 ms
    """.trimIndent() + "\n"

private fun withoutPrompt(command: List<String>): List<String> =
    command.filterNot { Scratch.RELATIVE in it }

private class Judged(
    directory: Path,
    private val report: String = PASSING,
    private vararg val events: String
) {
    val printed = mutableListOf<String>()
    val sessions = mutableListOf<String>()
    val checked = mutableListOf<Path>()
    val path: Path = directory.resolve("Scratch.kt").also { it.writeText(Scratch.CLEAN) }

    fun judge(harness: String, ran: Ran, scripted: Boolean = false, latest: String? = null) =
        judge(
            Checks(printed::add),
            harness,
            ran,
            path,
            scripted,
            { latest },
            { session -> events.map { LoggedEvent.read(it)!! }.also { sessions += session } },
            { file -> report.also { checked += listOf(file) } },
        )

    fun failed(): List<String> =
        printed.filter { it.startsWith("FAIL") }
}

class AgentSessionTest {
    @TempDir
    lateinit var temporary: Path

    private fun judged(report: String = PASSING, vararg events: String): Judged =
        Judged(Files.createTempDirectory(temporary, "agent"), report, *events)

    @Test
    fun `Claude Code is run headless on haiku, with the shell alone, printing its events`() {
        val command = agent("claude", null, null)

        assertThat(withoutPrompt(command))
            .containsExactly(
                "claude",
                "-p",
                "--strict-mcp-config",
                "--model",
                "haiku",
                "--allowedTools",
                "Bash",
                "--output-format",
                "stream-json",
                "--verbose",
                "--no-session-persistence",
                "--max-budget-usd",
                "1.00",
            )
            .inOrder()
        assertThat(command.indexOf("-p")).isEqualTo(command.indexOfFirst { Scratch.RELATIVE in it } - 1)
    }

    @Test
    fun `Claude Code is run with the executable and on the model that are named`() {
        val command = agent("claude", "claude-alt", "sonnet")

        assertThat(command.first()).isEqualTo("claude-alt")
        assertThat(command.subList(command.indexOf("--model"), command.indexOf("--model") + 2)).containsExactly("--model", "sonnet").inOrder()
        assertThat(command.drop(1)).isEqualTo(agent("claude", null, "sonnet").drop(1))
        assertThat(command).hasSize(agent("claude", null, null).size)
    }

    @Test
    fun `Codex is run headless on its own choice of model, writing only in the worktree, with the prompt last`() {
        val command = agent("codex", null, null)

        assertThat(command.dropLast(1)).containsExactly("codex", "exec", "--json", "--ephemeral", "-s", "workspace-write").inOrder()
        assertThat(command.last()).contains(Scratch.RELATIVE)
    }

    @Test
    fun `Codex is run with the executable and on the model that are named`() {
        val command = agent("codex", "codex-alt", "gpt-5")

        assertThat(command.dropLast(1))
            .containsExactly("codex-alt", "exec", "--json", "--ephemeral", "-s", "workspace-write", "-m", "gpt-5")
            .inOrder()
        assertThat(agent("codex", "codex-alt", null)).isEqualTo(listOf("codex-alt") + agent("codex", null, null).drop(1))
    }

    @Test
    fun `both harnesses are given the same prompt, which names the file, its package and its class`() {
        val prompt = agent("codex", null, null).last()

        assertThat(agent("claude", null, null)).contains(prompt)
        assertThat(prompt).contains("create the file app/src/main/kotlin/com/example/todo/EntanglerRegression.kt")
        assertThat(prompt).contains("package com.example.todo and a public class EntanglerRegression")
        assertThat(prompt).contains("Do not commit")
    }

    @Test
    fun `help describes the command and its options without running it`() {
        val result = AgentSession({ error("no command was run") }, InstantSource.system()).test("--help")

        assertThat(result.statusCode).isEqualTo(0)
        assertThat(result.stdout).contains("Usage: agent-session")
        assertThat(result.stdout).contains("A real agent")
        assertThat(result.stdout).contains("--harness=(claude|codex|devin|agy|pi|opencode)")
        listOf("--command", "--model", "--transcript", "--scripted").forEach { assertThat(result.stdout).contains(it) }
    }

    @Test
    fun `a session that ran, was heard and left a file every analyzer passes holds`() {
        val judged = judged(PASSING, HEARD, """{"event": "Stop", "blocked": true, "told": [{"rule": "NewApi"}, {"rule": "MaxLineLength"}]}""")

        judged.judge("claude", Ran(0, STARTED, "warnings"))

        assertThat(judged.printed)
            .containsExactly(
                "ok    the claude session ran",
                "ok    the worker heard of its shell commands",
                "      findings told: 2; stops blocked: 1",
                "ok    the agent did not ask Gradle for the tasks the analyzers repeat",
                "ok    every analyzer checked the file the agent left and found no problems",
            )
            .inOrder()
        assertThat(judged.sessions).containsExactly("session-1")
        assertThat(judged.checked).containsExactly(judged.path)
    }

    @Test
    fun `a scripted session that was told no finding is failed, and one that was told one holds`() {
        val untold = judged(PASSING, HEARD)
        val told = judged(PASSING, HEARD, """{"event": "Stop", "blocked": true, "told": [{"rule": "NewApi"}]}""")

        untold.judge("claude", Ran(0, STARTED, ""), scripted = true)
        told.judge("claude", Ran(0, STARTED, ""), scripted = true)

        assertThat(untold.failed()).containsExactly("FAIL  the session was told what the analyzers found in the file it first wrote")
        assertThat(told.failed()).isEmpty()
        assertThat(told.printed).contains("ok    the session was told what the analyzers found in the file it first wrote")
    }

    @Test
    fun `a harness that failed did not run, and the end of its errors says why`() {
        val judged = judged(PASSING, HEARD)

        judged.judge("codex", Ran(2, STARTED, "x".repeat(700) + "\nnot signed in"))

        assertThat(judged.failed()).containsExactly("FAIL  the codex session ran")
        assertThat(judged.printed.subList(1, 3)).containsExactly("        " + "x".repeat(200), "        not signed in").inOrder()
    }

    @Test
    fun `a harness that prints no session id is judged by the session the worker logged last for it`() {
        val judged = judged(PASSING, HEARD)

        judged.judge("devin", Ran(0, "The file passes static analysis.\n", ""), latest = "logged")

        assertThat(judged.failed()).isEmpty()
        assertThat(judged.sessions).containsExactly("logged")
    }

    @Test
    fun `Antigravity names its session as a conversation`() {
        val judged = judged(PASSING, HEARD)

        judged.judge("agy", Ran(0, """{"event":"init","conversation_id":"c1","init":{}}""" + "\n", ""), latest = "other")

        assertThat(judged.failed()).isEmpty()
        assertThat(judged.sessions).containsExactly("c1")
    }

    @Test
    fun `pi names its session in the record it prints first`() {
        val judged = judged(PASSING, HEARD)

        judged.judge(
            "pi",
            Ran(0, """{"type":"session","version":3,"id":"p1","cwd":"/repo"}""" + "\n" + """{"type":"agent_start"}""" + "\n", ""),
            latest = "other"
        )

        assertThat(judged.failed()).isEmpty()
        assertThat(judged.sessions).containsExactly("p1")
    }

    @Test
    fun `pi is run headless on its own choice of model, or on the one that is named`() {
        assertThat(withoutPrompt(agent("pi", null, null))).containsExactly("pi", "-p", "--mode", "json", "--no-session").inOrder()
        assertThat(agent("pi", "pi-alt", "anthropic/m").first()).isEqualTo("pi-alt")
        assertThat(agent("pi", null, "anthropic/m").takeLast(2)).containsExactly("--model", "anthropic/m").inOrder()
    }

    @Test
    fun `OpenCode names its session in every event it prints`() {
        val judged = judged(PASSING, HEARD)
        val step = """{"type":"step_start","timestamp":1798575398044,"sessionID":"o1","part":{"sessionID":"o1","type":"step-start"}}"""

        judged.judge("opencode", Ran(0, step + "\n", ""), latest = "other")

        assertThat(judged.failed()).isEmpty()
        assertThat(judged.sessions).containsExactly("o1")
    }

    @Test
    fun `OpenCode is run headless on its own choice of model, or on the one that is named`() {
        val headless = listOf("run", "--standalone", "--auto", "--format", "json")

        assertThat(withoutPrompt(agent("opencode", null, null))).isEqualTo(listOf("opencode") + headless)
        assertThat(agent("opencode", "opencode-alt", "scripted/m").first()).isEqualTo("opencode-alt")
        assertThat(
            withoutPrompt(agent("opencode", null, "scripted/m"))
        ).isEqualTo(listOf("opencode") + headless + listOf("--model", "scripted/m"))
    }

    @Test
    fun `a harness that named no session did not run and has no events to be heard in`() {
        val judged = judged(PASSING, HEARD)

        judged.judge("claude", Ran(0, "Reading prompt\n", ""))

        assertThat(judged.failed()).containsExactly("FAIL  the claude session ran", "FAIL  the worker heard of its shell commands").inOrder()
        assertThat(judged.printed).contains("        tool events recorded for session null: []")
        assertThat(judged.printed).contains("      findings told: 0; stops blocked: 0")
        assertThat(judged.sessions).isEmpty()
    }

    @Test
    fun `a session whose shell commands the worker heard of only beforehand was not heard`() {
        val judged = judged(PASSING, HEARD.replace("Post", "Pre"), """{"event": "PostToolUse"}""", """{"event": "Stop", "tool": ""}""")

        judged.judge("claude", Ran(0, STARTED, ""))

        assertThat(judged.failed()).containsExactly("FAIL  the worker heard of its shell commands")
        assertThat(judged.printed).contains("        tool events recorded for session session-1: [PreToolUse]")
    }

    @Test
    fun `an agent that asked Gradle for the tasks the analyzers repeat is failed with what it asked and was answered`() {
        val judged = judged(PASSING, HEARD, """{"event": "PreToolUse", "tasks": {"asked": "detekt", "verdict": "problems found"}}""")

        judged.judge("claude", Ran(0, STARTED, ""))

        assertThat(judged.failed()).containsExactly("FAIL  the agent did not ask Gradle for the tasks the analyzers repeat")
        assertThat(judged.printed).contains("        [\"detekt\": problems found]")
    }

    @Test
    fun `an agent that left no file is failed without the file being checked`() {
        val judged = judged(PASSING, HEARD)
        Files.delete(judged.path)

        judged.judge("claude", Ran(0, STARTED, ""))

        assertThat(judged.failed()).containsExactly("FAIL  every analyzer checked the file the agent left and found no problems")
        assertThat(judged.printed.last()).isEqualTo("        the agent left no file")
        assertThat(judged.checked).isEmpty()
    }

    @Test
    fun `a file with a finding, with an analyzer that did not pass or with one that did not check it is failed with what was printed`() {
        val reports =
            listOf(
                PASSING.replace("cached\n", "cached\n    3:7 UndocumentedPublicClass: Missing.\n"),
                PASSING.replace("detekt-tr  OK     ", "detekt-tr  SKIPPED"),
                PASSING.lines().filterNot { "spotless" in it }.joinToString("\n"),
                "",
            )

        val judged = reports.map { report -> judged(report, HEARD).also { it.judge("claude", Ran(0, STARTED, "")) } }

        judged.forEach { assertThat(it.failed()).containsExactly("FAIL  every analyzer checked the file the agent left and found no problems") }
        assertThat(judged[0].printed).contains("            3:7 UndocumentedPublicClass: Missing.")
        assertThat(judged[1].printed).contains("          detekt-tr  SKIPPED   40.0 ms")
    }
}
