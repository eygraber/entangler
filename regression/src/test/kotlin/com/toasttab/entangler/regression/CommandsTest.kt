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
import com.toasttab.entangler.harness.opencode.OpenCode
import com.toasttab.entangler.harness.pi.Pi
import com.toasttab.entangler.log.LoggedEvent
import com.toasttab.entangler.log.ToldFinding
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val PASSING =
    """
    app/src/main/kotlin/com/example/todo/EntanglerRegression.kt
      lint       OK        81.3 ms
      detekt-tr  OK        40.0 ms
      detekt     OK        cached
      spotless   OK        2.0 ms
    """.trimIndent() + "\n"
private const val HOOKS =
    """{"hooks": {"Stop": [{"hooks": [{"type": "command", "command": "~/.entangler/bin/entangle hook claude", "timeout": 15}]}]}}"""
private val TOLD = listOf(ToldFinding(rule = "NewApi"))

private fun heard(session: String, harness: String, at: Long = 0): LoggedEvent =
    LoggedEvent(at = at, session = session, harness = harness, event = "PostToolUse", tool = "Bash")

/** A clock that only [pause] moves. */
private class Paused : Clock() {
    val pauses = mutableListOf<Duration>()
    private var now = Instant.EPOCH

    fun pause(time: Duration) {
        pauses += time
        now += time
    }

    override fun instant(): Instant =
        now

    override fun getZone(): ZoneId =
        ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock =
        this
}

class CommandsTest {
    @TempDir
    lateinit var temporary: Path

    private lateinit var stage: Stage

    private val scratch
        get() = stage.worktree.resolve(Scratch.RELATIVE)

    @BeforeEach
    fun stage() {
        stage = Stage(temporary)
    }

    @AfterEach
    fun close() {
        stage.close()
    }

    /** A stand-in for a harness's executable, which notes its environment and its words, leaves the scratch file clean and prints [printed]. */
    private fun agent(printed: String): Path {
        val agent = temporary.resolve("agent")
        agent.writeText(
            "#!/bin/sh\nenv > \"$0.environment\"\nprintf '%s\\n' \"$@\" > \"$0.words\"\n${written(Scratch.CLEAN)}\necho '$printed'\n"
        )
        agent.toFile().setExecutable(true)
        return agent
    }

    private fun given(agent: Path): Map<String, String> =
        agent.resolveSibling("agent.environment").readLines().filter {
            '=' in it
        }.associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun words(agent: Path): List<String> =
        agent.resolveSibling("agent.words").readLines()

    private fun session(vararg arguments: String, clock: InstantSource = InstantSource.system()) =
        AgentSession({ stage.site }, clock).test(arguments.toList())

    @Test
    fun `an agent session holds when the worker heard the agent's shell commands and every analyzer passes the file it left`() {
        val agent = agent("""{"type":"system","session_id":"session-1"}""")
        val transcript = temporary.resolve("transcript.jsonl")
        stage.says("check", PASSING)
        stage.logged(heard("session-1", "claude"))

        val result = session("--command", agent.toString(), "--transcript", transcript.toString())

        val worktree = stage.worktree.toRealPath()
        assertThat(result.statusCode).isEqualTo(0)
        assertThat(stage.asked())
            .containsExactly("sync ${stage.worktree}", "start", "mode", "check ${worktree.resolve(Scratch.RELATIVE)}")
            .inOrder()
        assertThat(given(agent)["PWD"]).isEqualTo(worktree.toString())
        assertThat(words(agent).first()).isEqualTo("-p")
        assertThat(transcript.readText()).isEqualTo("""{"type":"system","session_id":"session-1"}""" + "\n")
        assertThat(scratch.exists()).isFalse()
    }

    @Test
    fun `an agent session does not hold when an analyzer reports a problem in the file the agent left`() {
        val agent = agent("""{"type":"system","session_id":"session-1"}""")
        stage.says("check", PASSING + "    3:7 UndocumentedPublicClass: Missing.\n")
        stage.logged(heard("session-1", "claude"))

        val result = session("--command", agent.toString())

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(scratch.exists()).isFalse()
    }

    @Test
    fun `a harness that names no session is judged by the session the worker logged last for it since the agent started`() {
        val agent = agent("The file passes static analysis.")
        stage.says("check", PASSING)
        stage.logged(LoggedEvent(at = 5, session = "earlier", harness = "devin", event = "Stop"), heard("later", "devin", at = 20))

        val since = session("--harness", "devin", "--command", agent.toString(), clock = InstantSource.fixed(Instant.ofEpochMilli(10)))
        val after = session("--harness", "devin", "--command", agent.toString(), clock = InstantSource.fixed(Instant.ofEpochMilli(30)))

        assertThat(since.statusCode).isEqualTo(0)
        assertThat(after.statusCode).isEqualTo(1)
    }

    @Test
    fun `a scripted session of a harness the script does not answer is refused before the agent is run`() {
        val agent = agent("")

        val result = session("--harness", "codex", "--scripted", "llmposter", "--command", agent.toString())

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).isEqualTo("--scripted answers Claude Code, pi and OpenCode only\n")
        assertThat(agent.resolveSibling("agent.words").exists()).isFalse()
    }

    @Test
    fun `a scripted Claude Code session is refused when the home entangler is installed for has no hooks of its`() {
        val settings = stage.claude.resolve("settings.json")

        val missing = session("--scripted", "llmposter")
        settings.writeText("""{"hooks": {"Stop": [{"hooks": [{"type": "command", "command": "their-own-bell"}]}]}}""")
        val theirs = session("--scripted", "llmposter")

        assertThat(listOf(missing.statusCode, theirs.statusCode)).containsExactly(1, 1)
        assertThat(missing.stderr).isEqualTo("$settings has no entangler hooks: run bin/entangle install claude first\n")
        assertThat(theirs.stderr).isEqualTo(missing.stderr)
    }

    @Test
    fun `a scripted Claude Code session runs in a home of its own with the installed hooks sent to this installation, asking the model`() {
        val agent = agent("""{"type":"system","session_id":"session-1"}""")
        stage.claude.resolve("settings.json").writeText(HOOKS)
        stage.says("check", PASSING)
        stage.logged(heard("session-1", "claude").copy(told = TOLD))

        val result = session("--scripted", modelStandIn(temporary).toString(), "--command", agent.toString())

        val scripted = stage.installation.home.resolve("var/regression-scripted")
        val given = given(agent)
        assertThat(result.statusCode).isEqualTo(0)
        assertThat(given["CLAUDE_CONFIG_DIR"]).isEqualTo(scripted.resolve("home").toString())
        assertThat(given["ANTHROPIC_BASE_URL"]).matches("http://127\\.0\\.0\\.1:\\d+")
        assertThat(scripted.resolve("home/settings.json").readText()).contains("\"command\":\"${stage.installation.launcher} hook claude\"")
        assertThat(scripted.resolve("fixtures.yaml").readText()).isEqualTo(script(CLAUDE_SHELL, described = true).text())
        assertThat(words(agent)).containsAtLeast("--model", "haiku").inOrder()
    }

    @Test
    fun `a scripted session that was told no finding does not hold`() {
        val agent = agent("""{"type":"system","session_id":"session-1"}""")
        stage.claude.resolve("settings.json").writeText(HOOKS)
        stage.says("check", PASSING)
        stage.logged(heard("session-1", "claude"))

        val result = session("--scripted", modelStandIn(temporary).toString(), "--command", agent.toString())

        assertThat(result.statusCode).isEqualTo(1)
    }

    @Test
    fun `a scripted pi session runs in a home of its own that holds the extension, on the model the script answers as`() {
        val agent = agent("""{"type":"session","version":3,"id":"p1"}""")
        stage.says("check", PASSING)
        stage.logged(heard("p1", "pi").copy(told = TOLD))

        val result = session("--harness", "pi", "--scripted", modelStandIn(temporary).toString(), "--command", agent.toString())

        val scripted = stage.installation.home.resolve("var/regression-scripted-pi")
        val home = scripted.resolve("home")
        assertThat(result.statusCode).isEqualTo(0)
        assertThat(given(agent)).containsAtLeast("HOME", home.toString(), "PI_OFFLINE", "1")
        assertThat(home.resolve(".pi/agent/extensions/entangler.ts").readText()).isEqualTo(Pi().setup.content)
        assertThat(home.resolve(".pi/agent/models.json").readText()).containsMatch("\"baseUrl\":\"http://127\\.0\\.0\\.1:\\d+\"")
        assertThat(home.resolve(".entangler/bin/entangle").readText()).contains(stage.installation.launcher.toString())
        assertThat(scripted.resolve("fixtures.yaml").readText()).isEqualTo(script(PI_SHELL, described = false).text())
        assertThat(words(agent).takeLast(2)).containsExactly("--model", PI_MODEL).inOrder()
    }

    @Test
    fun `a scripted OpenCode session runs in a home of its own that holds the plugin, on the model that is named`() {
        val agent = agent("""{"type":"step_start","sessionID":"o1"}""")
        stage.says("check", PASSING)
        stage.logged(heard("o1", "opencode").copy(told = TOLD))
        val model = modelStandIn(temporary).toString()

        val result = session("--harness", "opencode", "--scripted", model, "--command", agent.toString(), "--model", "scripted/other")

        val scripted = stage.installation.home.resolve("var/regression-scripted-opencode")
        val home = scripted.resolve("home")
        assertThat(result.statusCode).isEqualTo(0)
        assertThat(given(agent)).containsAtLeast("HOME", home.toString(), "OPENCODE_DISABLE_AUTOUPDATE", "1")
        assertThat(home.resolve(".config/opencode/plugins/entangler.ts").readText()).isEqualTo(OpenCode().setup.content)
        assertThat(home.resolve(".config/opencode/opencode.json").readText()).containsMatch("\"baseURL\":\"http://127\\.0\\.0\\.1:\\d+/v1\"")
        assertThat(scripted.resolve("fixtures.yaml").readText()).isEqualTo(script(OPENCODE_SHELL, described = false).text())
        assertThat(words(agent)).containsAtLeast("--model", "scripted/other").inOrder()
    }

    @Test
    fun `a shell session is sent as one started in the main checkout whose commands change into the second worktree`() {
        val clock = Paused()

        val result = ShellSession({ stage.site }, clock, clock::pause).test(emptyList())

        val heard = stage.heard()
        val worktree = stage.worktree.toRealPath()
        assertThat(result.statusCode).isEqualTo(1)
        assertThat(heard.map { it.session }.distinct()).containsExactly("regression-0")
        assertThat(heard.map { it.directory }.distinct()).containsExactly(stage.main.toRealPath().toString())
        assertThat(heard.map { it.name }.take(3)).containsExactly("SessionStart", "UserPromptSubmit", "PreToolUse").inOrder()
        assertThat(heard.last().name).isEqualTo("Stop")
        assertThat(heard.mapNotNull { it.command }.filterNot { it.startsWith("cd $worktree && ") }).isEmpty()
        assertThat(stage.asked()).contains("format ${worktree.resolve(Scratch.RELATIVE)}")
    }

    @Test
    fun `a shell session waits a second between the commands that only look, and leaves no scratch file behind`() {
        val clock = Paused()

        ShellSession({ stage.site }, clock, clock::pause).test(emptyList())

        assertThat(clock.pauses.distinct()).containsExactly(Duration.ofSeconds(1))
        assertThat(clock.pauses).hasSize(4 + 60 + 60 + 30)
        assertThat(stage.changed()).isEmpty()
        assertThat(stage.worktree.resolve(Scratch.LAYOUT_RELATIVE).exists()).isFalse()
    }

    @Test
    fun `the extension command asks a worker it restarted what a session's start is told with the extension and without it`() {
        stage.replying = { """{"hookSpecificOutput": {"additionalContext": "Skip detekt."}}""" }

        val result = Extension { stage.site }.test(emptyList())

        val worktree = stage.worktree.toRealPath()
        val checked = "check ${worktree.resolve(SCRATCH)}"
        val restarted = listOf("stop", "sync $worktree")
        assertThat(result.statusCode).isEqualTo(1)
        assertThat(stage.asked().drop(3)).isEqualTo(restarted + listOf(checked, "status") + restarted + listOf(checked, "stop"))
        assertThat(stage.heard().map { it.session }).containsExactly("extension-with", "extension-without").inOrder()
        assertThat(stage.heard().map { it.name to it.directory }.distinct()).containsExactly("SessionStart" to worktree.toString())
        assertThat(stage.changed()).isEmpty()
    }

    @Test
    fun `against-gradle asks Gradle for the module's tasks without asking the worker to tell, and puts back what it changed`() {
        val result = AgainstGradle { stage.site }.test(emptyList())

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(stage.asked().subList(0, 2)).containsExactly("sync ${stage.worktree}", "start").inOrder()
        assertThat(stage.asked()).doesNotContain("mode")
        assertThat(stage.built().drop(1).first()).isEqualTo("--continue --console=plain -q :app:detekt :app:detektDebug :app:lintDebug")
        assertThat(
            stage.built()
        ).containsAtLeast("--continue --console=plain -q :app:spotlessApply", "--continue --console=plain -q :app:compileReleaseKotlin")
        assertThat(stage.worktree.resolve(Scratch.MANIFEST_FILE).readText()).isEqualTo(MANIFEST)
        assertThat(stage.worktree.resolve("app/build.gradle.kts").readText()).isEqualTo(BUILD_SCRIPT)
        assertThat(stage.changed()).isEmpty()
    }
}
