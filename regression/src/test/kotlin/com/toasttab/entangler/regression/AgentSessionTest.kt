package com.toasttab.entangler.regression

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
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
    report: String = PASSING,
    vararg events: String
) {
    val printed = mutableListOf<String>()
    val sessions = mutableListOf<String>()
    val checked = mutableListOf<Path>()
    val path: Path = Files.createTempDirectory("agent").resolve("Scratch.kt").also { it.writeText(Scratch.CLEAN) }
    val judgment =
        AgentJudgment(
            Checks(printed::add),
            printed::add,
            { session -> events.map { Json.parseToJsonElement(it).jsonObject }.also { sessions += session } },
            { file -> report.also { checked += listOf(file) } },
        )

    fun failed(): List<String> =
        printed.filter { it.startsWith("FAIL") }
}

class AgentSessionTest {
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
            ).inOrder()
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
    fun `help describes the command and its four options without running it`() {
        val result = AgentSession().test("--help")

        assertThat(result.statusCode).isEqualTo(0)
        assertThat(result.stdout).contains("Usage: agent-session")
        assertThat(result.stdout).contains("A real agent")
        assertThat(result.stdout).contains("--harness=(claude|codex)")
        listOf("--command", "--model", "--transcript").forEach { assertThat(result.stdout).contains(it) }
    }

    @Test
    fun `a harness other than Claude Code and Codex is refused`() {
        val result = AgentSession().test("--harness gemini")

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stdout).isEmpty()
        assertThat(result.stderr).contains("invalid value for --harness: invalid choice: gemini. (choose from claude, codex)")
    }

    @Test
    fun `an option that is not one of the four is refused`() {
        val result = AgentSession().test("--budget 2")

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).contains("no such option --budget")
    }

    @Test
    fun `an option given no value is refused`() {
        val refused = listOf("--harness", "--command", "--model", "--transcript").map { AgentSession().test(it) }

        assertThat(refused.map { it.statusCode }).containsExactly(1, 1, 1, 1)
        assertThat(refused.map { it.stderr }.filterNot { "requires a value" in it }).isEmpty()
    }

    @Test
    fun `a word that is not an option is refused`() {
        val result = AgentSession().test("--harness codex now")

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).contains("got unexpected extra argument (now)")
    }

    @Test
    fun `a session that ran, was heard and left a file every analyzer passes holds`() {
        val judged = Judged(PASSING, HEARD, """{"event": "Stop", "blocked": true, "told": [{"rule": "NewApi"}, {"rule": "MaxLineLength"}]}""")

        judged.judgment.judge("claude", Ran(0, STARTED, "warnings"), judged.path)

        assertThat(judged.printed)
            .containsExactly(
                "ok    the claude session ran",
                "ok    the worker heard of its shell commands",
                "      findings told: 2; stops blocked: 1",
                "ok    the agent did not ask Gradle for the tasks the analyzers repeat",
                "ok    every analyzer checked the file the agent left and found no problems",
            ).inOrder()
        assertThat(judged.sessions).containsExactly("session-1")
        assertThat(judged.checked).containsExactly(judged.path)
    }

    @Test
    fun `a harness that failed did not run, and the end of its errors says why`() {
        val judged = Judged(PASSING, HEARD)

        judged.judgment.judge("codex", Ran(2, STARTED, "x".repeat(700) + "\nnot signed in"), judged.path)

        assertThat(judged.failed()).containsExactly("FAIL  the codex session ran")
        assertThat(judged.printed.subList(1, 3)).containsExactly("        " + "x".repeat(200), "        not signed in").inOrder()
    }

    @Test
    fun `a harness that named no session did not run and has no events to be heard in`() {
        val judged = Judged(PASSING, HEARD)

        judged.judgment.judge("claude", Ran(0, "Reading prompt\n", ""), judged.path)

        assertThat(judged.failed()).containsExactly("FAIL  the claude session ran", "FAIL  the worker heard of its shell commands").inOrder()
        assertThat(judged.printed).contains("        tool events recorded for session null: []")
        assertThat(judged.printed).contains("      findings told: 0; stops blocked: 0")
        assertThat(judged.sessions).isEmpty()
    }

    @Test
    fun `a session whose shell commands the worker heard of only beforehand was not heard`() {
        val judged = Judged(PASSING, HEARD.replace("Post", "Pre"), """{"event": "PostToolUse"}""", """{"event": "Stop", "tool": ""}""")

        judged.judgment.judge("claude", Ran(0, STARTED, ""), judged.path)

        assertThat(judged.failed()).containsExactly("FAIL  the worker heard of its shell commands")
        assertThat(judged.printed).contains("        tool events recorded for session session-1: [PreToolUse]")
    }

    @Test
    fun `an agent that asked Gradle for the tasks the analyzers repeat is failed with what it asked and was answered`() {
        val judged = Judged(PASSING, HEARD, """{"event": "PreToolUse", "tasks": {"asked": ["detekt"], "verdict": "problems found"}}""")

        judged.judgment.judge("claude", Ran(0, STARTED, ""), judged.path)

        assertThat(judged.failed()).containsExactly("FAIL  the agent did not ask Gradle for the tasks the analyzers repeat")
        assertThat(judged.printed).contains("        [[\"detekt\"]: problems found]")
    }

    @Test
    fun `an agent that left no file is failed without the file being checked`() {
        val judged = Judged(PASSING, HEARD)
        Files.delete(judged.path)

        judged.judgment.judge("claude", Ran(0, STARTED, ""), judged.path)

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

        val judged = reports.map { report -> Judged(report, HEARD).also { it.judgment.judge("claude", Ran(0, STARTED, ""), it.path) } }

        judged.forEach { assertThat(it.failed()).containsExactly("FAIL  every analyzer checked the file the agent left and found no problems") }
        assertThat(judged[0].printed).contains("            3:7 UndocumentedPublicClass: Missing.")
        assertThat(judged[1].printed).contains("          detekt-tr  SKIPPED   40.0 ms")
    }

    @Test
    fun `a Claude Code session is the first session id its events name`() {
        val output = """{"type":"system","session_id":"first"}""" + "\n" + """{"type":"result","session_id":"second"}""" + "\n"

        assertThat(sessionOf(output)).isEqualTo("first")
    }

    @Test
    fun `a Codex session is the thread its events name`() {
        assertThat(sessionOf("""{"type":"thread.started","thread_id":"thread"}""")).isEqualTo("thread")
    }

    @Test
    fun `lines that are not events and ids that are empty are passed over`() {
        val output = listOf("Reading prompt", "[1, 2]", """{"session_id":""}""", """{"session_id":"","thread_id":"thread"}""").joinToString("\n")

        assertThat(sessionOf(output)).isEqualTo("thread")
    }

    @Test
    fun `output that names no session has none`() {
        assertThat(sessionOf("")).isNull()
        assertThat(sessionOf("""{"type":"error"}""")).isNull()
    }
}
