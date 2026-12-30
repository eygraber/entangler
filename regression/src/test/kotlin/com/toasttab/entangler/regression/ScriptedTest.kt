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

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val LAUNCHER = Path.of("/opt/entangler/bin/entangle")

private const val INSTALLED =
    """{
  "model": "opus",
  "hooks": {
    "SessionStart": [{"hooks": [{"type": "command", "command": "~/.entangler/bin/entangle hook claude", "timeout": 15}]}],
    "PreToolUse": [
      {"matcher": "Bash", "hooks": [{"type": "command", "command": "their-own-check"}]},
      {"matcher": "Edit|Write|MultiEdit|Bash", "hooks": [{"type": "http", "url": "http://127.0.0.1:47912/hook/claude", "timeout": 30}]}
    ],
    "Notification": [{"hooks": [{"type": "command", "command": "their-own-bell"}]}]
  }
}"""

private fun settings(text: String): JsonObject =
    Json.parseToJsonElement(text).jsonObject

private fun claude(): Script =
    script(CLAUDE_SHELL, described = true)

private fun Turn.command(): String? =
    response.toolCalls?.single()?.arguments?.command

private fun JsonObject.text(key: String): String? =
    get(key)?.jsonPrimitive?.content

class ScriptedTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `a scripted session's home is made anew with the settings alone`() {
        val home = temporary.resolve("home")
        home.resolve("projects").createDirectories().resolve("left.jsonl").writeText("an earlier session")

        scriptedHome(home, settings(INSTALLED))

        assertThat(home.listDirectoryEntries().map { it.name }).containsExactly("settings.json")
        assertThat(home.resolve("settings.json").readText()).isEqualTo(settings(INSTALLED).toString())
    }

    @Test
    fun `a model that ends before it answers is refused with where it logged, after its fixtures were written for it`() {
        val executable = temporary.resolve("model").also { it.writeText("#!/bin/sh\necho \"given $*\"\nexit 1\n") }
        executable.toFile().setExecutable(true)
        val directory = temporary.resolve("scripted")

        val refused = assertThrows<PrintMessage> { ScriptedModel(executable, directory, claude(), InstantSource.system()) }

        val log = directory.resolve("llmposter.log")
        assertThat(refused).hasMessageThat().matches("\\Q$executable\\E did not answer on http://127\\.0\\.0\\.1:\\d+: see \\Q$log\\E")
        assertThat(log.readText()).startsWith("given --fixtures ${directory.resolve("fixtures.yaml")} --port ")
        assertThat(directory.resolve("fixtures.yaml").readText()).isEqualTo(claude().text())
    }

    @Test
    fun `the script writes the file with problems, stops and writes the file the analyzers pass, a state at a time`() {
        val turns = claude().fixtures

        assertThat(turns.map { it.scenario.requiredState }).containsExactly("", "written", "stopped", "fixed").inOrder()
        assertThat(turns.map { it.scenario.setState }).containsExactly("written", "stopped", "fixed", "fixed").inOrder()
        assertThat(turns.map { turn -> turn.response.toolCalls?.single()?.arguments?.command })
            .containsExactly(written(Scratch.PROBLEMS), null, written(Scratch.CLEAN), null)
            .inOrder()
        assertThat(written(Scratch.CLEAN)).startsWith("cat > ${Scratch.RELATIVE} <<'")
        assertThat(written(Scratch.CLEAN).lines().drop(1).dropLast(1).joinToString("\n", postfix = "\n")).isEqualTo(Scratch.CLEAN)
    }

    @Test
    fun `the fixtures are written as llmposter reads them, with nothing where a turn has nothing to say`() {
        val written = claude().text()

        assertThat(
            written
        ).startsWith("""{"fixtures":[{"provider":"anthropic","match":{"tool_schema":"Bash"},"scenario":{"name":"agent-session",""")
        assertThat(written).contains(""""required_state":"written","set_state":"stopped"},"response":{"content":"The file is written."}}""")
        assertThat(written).contains(""""response":{"tool_calls":[{"name":"Bash","arguments":{"command":""")
        assertThat(written).doesNotContain("null")
    }

    @Test
    fun `a match on the tool alone and a call of a command alone are written with nothing else`() {
        assertThat(Json.encodeToString(Match.serializer(), Match("bash"))).isEqualTo("""{"tool_schema":"bash"}""")
        assertThat(Json.encodeToString(Arguments.serializer(), Arguments("ls"))).isEqualTo("""{"command":"ls"}""")
    }

    @Test
    fun `a model that has not answered by the time its clock says it had to is refused, and stopped`() {
        val directory = Files.createTempDirectory("scripted")
        val silent = directory.resolve("silent")
        silent.writeText("#!/bin/sh\nexec sleep 600\n")
        silent.toFile().setExecutable(true)
        val times = listOf(Instant.EPOCH, Instant.EPOCH + Duration.ofMinutes(1)).iterator()

        val refused = assertThrows<PrintMessage> { ScriptedModel(silent, directory.resolve("model"), claude()) { times.next() } }

        assertThat(refused).hasMessageThat().startsWith("$silent did not answer on http://127.0.0.1:")
    }

    @Test
    fun `every turn answers Claude Code's requests that offer the shell, and none answers any other request`() {
        val turns = claude().fixtures

        assertThat(turns.map { it.provider }.distinct()).containsExactly("anthropic")
        assertThat(turns.map { it.match.toolSchema }.distinct()).containsExactly("Bash")
        assertThat(claude().text()).doesNotContain("catch_all")
    }

    @Test
    fun `a script for pi calls pi's shell tool with a command alone, in the same turns`() {
        val pi = script(PI_SHELL, described = false)
        val calls = pi.fixtures.mapNotNull { it.response.toolCalls?.single() }

        assertThat(pi.fixtures.map { it.match.toolSchema }.distinct()).containsExactly("bash")
        assertThat(calls.map { it.name }).containsExactly("bash", "bash")
        assertThat(pi.text()).doesNotContain("description")
        assertThat(pi.fixtures.map { it.command() }).isEqualTo(claude().fixtures.map { it.command() })
        assertThat(claude().fixtures.mapNotNull { it.response.toolCalls?.single()?.arguments?.description })
            .containsExactly("Write the class", "Write the class the analyzers pass")
            .inOrder()
    }

    @Test
    fun `no turn of the script follows a tool call with another, which llmposter would refuse`() {
        val calls = claude().fixtures.map { it.command() != null }

        assertThat(calls.zipWithNext().none { (one, next) -> one && next }).isTrue()
    }

    @Test
    fun `the file is written again only when the request carries the line entangler holds a stop with for it`() {
        val carried = claude().fixtures.map { it.match.bodyJsonpath }

        assertThat(carried.filterNotNull()).hasSize(1)
        assertThat(carried[2]).contains("static-analysis findings from this session")
        assertThat(carried[2]).contains(Scratch.NAME)
    }

    @Test
    fun `a scripted home has entangler's hooks alone, sent to the installation the session is run for`() {
        val settings = scriptedSettings(settings(INSTALLED), LAUNCHER, 47_990)!!
        val hooks = settings.getValue("hooks").jsonObject

        assertThat(settings.keys).containsExactly("hooks")
        assertThat(hooks.keys).containsExactly("SessionStart", "PreToolUse")
        val started = hooks.getValue("SessionStart").jsonArray.single().jsonObject.getValue("hooks").jsonArray.single().jsonObject
        val before = hooks.getValue("PreToolUse").jsonArray.single().jsonObject
        assertThat(started.text("command")).isEqualTo("/opt/entangler/bin/entangle hook claude")
        assertThat(started.text("timeout")).isEqualTo("15")
        assertThat(before.text("matcher")).isEqualTo("Edit|Write|MultiEdit|Bash")
        assertThat(before.getValue("hooks").jsonArray.single().jsonObject.text("url")).isEqualTo("http://127.0.0.1:47990/hook/claude")
    }

    @Test
    fun `settings without entangler's hooks make no scripted home`() {
        val theirs = settings("""{"hooks": {"Stop": [{"hooks": [{"type": "command", "command": "their-own-check"}]}]}}""")

        assertThat(scriptedSettings(theirs, LAUNCHER, 47_990)).isNull()
        assertThat(scriptedSettings(settings("{}"), LAUNCHER, 47_990)).isNull()
    }

    @Test
    fun `a scripted session is signed in nowhere and asks the scripted model alone`() {
        val theirs =
            mapOf(
                "PATH" to "/usr/bin",
                "ANTHROPIC_AUTH_TOKEN" to "theirs",
                "CLAUDE_CODE_USE_BEDROCK" to "1",
                "ANTHROPIC_API_KEY" to "theirs"
            )

        val environment = scriptedEnvironment(theirs, Path.of("/var/home"), "http://127.0.0.1:4000")

        assertThat(environment)
            .containsExactly(
                "PATH",
                "/usr/bin",
                "CLAUDE_CONFIG_DIR",
                "/var/home",
                "ANTHROPIC_BASE_URL",
                "http://127.0.0.1:4000",
                "ANTHROPIC_API_KEY",
                "dummy",
                "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC",
                "1",
                "CLAUDE_CODE_MAX_RETRIES",
                "0",
            )
    }

    @Test
    fun `the installed hooks are read from the home the environment names, else from the person's own`() {
        assertThat(installedSettings(mapOf("CLAUDE_CONFIG_DIR" to "/elsewhere"), "/home/dev")).isEqualTo(Path.of("/elsewhere/settings.json"))
        assertThat(installedSettings(emptyMap(), "/home/dev")).isEqualTo(Path.of("/home/dev/.claude/settings.json"))
    }

    @Test
    fun `a model's stand-in that ends before it answers is refused, with its fixtures and what it printed kept`() {
        val executable = temporary.resolve("llmposter")
        executable.writeText("#!/bin/sh\necho \"given: $*\"\n")
        executable.toFile().setExecutable(true)
        val directory = temporary.resolve("scripted")

        val refused = assertThrows<PrintMessage> { ScriptedModel(executable, directory, claude(), InstantSource.system()) }

        assertThat(refused.message).startsWith("$executable did not answer on http://127.0.0.1:")
        assertThat(refused.message).endsWith(": see ${directory.resolve("llmposter.log")}")
        assertThat(directory.resolve("fixtures.yaml").exists()).isTrue()
        assertThat(directory.resolve("llmposter.log").readText()).startsWith("given: --fixtures ${directory.resolve("fixtures.yaml")} --port ")
    }
}
