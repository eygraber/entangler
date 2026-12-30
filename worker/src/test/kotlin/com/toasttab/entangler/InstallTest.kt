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
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.cli.Install
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Layout
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.harness.antigravity.Antigravity
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.harness.codex.Codex
import com.toasttab.entangler.harness.devin.Devin
import com.toasttab.entangler.harness.opencode.OpenCode
import com.toasttab.entangler.harness.pi.Pi
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val EXISTING =
    """{
  "permissions": {
    "allow": [
      "Bash(ls)"
    ]
  },
  "hooks": {
    "PostToolUse": [
      {
        "matcher": "Write",
        "hooks": [
          {
            "type": "command",
            "command": "/other/tool"
          }
        ]
      }
    ]
  }
}
"""
private const val URL = "http://127.0.0.1:47912/hook/claude"
private const val LAUNCHED = "~/.entangler/bin/entangle hook"
private val CLAUDE = ClaudeCode()
private val CODEX = Codex()
private val DEVIN = Devin()
private val AGY = Antigravity()
private val OPENCODE = OpenCode()
private val PI = Pi()
private const val EXTENSION = "// Written by entangler.\nexport default 1;\n"

/** A harness whose install is a file of this tool's own. */
private object Extended : Harness {
    override val name = "extended"
    override val title = "Extended"
    override val setup =
        Setup(".extended/agent", "extensions/entangler.ts", true, emptyList(), null, "Extended: reload.", Layout.WHOLE, EXTENSION)

    override fun event(payload: HookPayload): Event? =
        null

    override fun reply(event: Event, answer: Answer): String =
        NOTHING
}

private val HARNESSES = listOf(CLAUDE, CODEX, DEVIN, AGY, OPENCODE, PI, Extended)

class InstallTest {
    private val base: Path = Files.createTempDirectory("install").toRealPath()
    private val user = base.resolve("user")
    private val tool = base.resolve("tool").createDirectories()
    private val install = Install(homeAt(tool), user, HARNESSES)
    private val settings = user.resolve(".claude/settings.json")
    private val second = user.resolve(".claude-second/settings.json")
    private val codexHooks = user.resolve(".codex/hooks.json")
    private val codexConfig = user.resolve(".codex/config.toml")
    private val devinConfig = user.resolve(".config/devin/config.json")
    private val agyHooks = user.resolve(".gemini/config/hooks.json")
    private val openCodePlugin = user.resolve(".config/opencode/plugins/entangler.ts")
    private val piExtension = user.resolve(".pi/agent/extensions/entangler.ts")
    private val extension = user.resolve(".extended/agent/extensions/entangler.ts")
    private val link = user.resolve(".entangler")

    init {
        val directories =
            listOf(".claude", ".claude-second", ".claude2", ".codex", ".config/devin", ".gemini/config", ".config/opencode", ".pi/agent")
        (directories + ".extended/agent").forEach {
            user.resolve(it).createDirectories()
        }
    }

    private fun occurrences(file: Path, text: String): Int =
        Regex(Regex.escape(text)).findAll(file.readText()).count()

    @Test
    fun `installing for claude writes every install's settings and keeps what they held`() {
        settings.writeText(EXISTING)

        install.install(CLAUDE)

        val written = settings.readText()
        assertThat(written).contains("/other/tool")
        assertThat(written).contains("Bash(ls)")
        assertThat(written).contains("\"$URL\"")
        assertThat(written).contains("$LAUNCHED claude")
        assertThat(written).contains("Edit|Write|MultiEdit|Bash")
        assertThat(second.readText()).contains("\"$URL\"")
        assertThat(user.resolve(".claude2/settings.json").exists()).isFalse()
    }

    @Test
    fun `what is written names no token and nothing of where this installation is`() {
        install.install(CLAUDE)
        install.install(CODEX)

        listOf(settings, codexHooks, codexConfig).forEach { assertThat(it.readText()).doesNotContain(base.toString()) }
        assertThat(occurrences(settings, "/hook/claude\"")).isEqualTo(4)
    }

    @Test
    fun `the link the hooks go through points at this installation, and replaces one to another`() {
        Files.createSymbolicLink(link, base.resolve("elsewhere"))

        assertThat(install.link()).isNull()

        assertThat(Files.readSymbolicLink(link)).isEqualTo(tool)
    }

    @Test
    fun `a directory in the link's place is left alone unless it is this installation`() {
        link.createDirectories()

        assertThat(install.link()).contains("in the way")
        assertThat(Install(homeAt(link), user, HARNESSES).link()).isNull()
    }

    @Test
    fun `installing twice does not duplicate handlers`() {
        install.install(CLAUDE)
        install.install(CLAUDE)

        assertThat(occurrences(settings, URL)).isEqualTo(4)
        assertThat(occurrences(settings, "$LAUNCHED claude")).isEqualTo(2)
    }

    @Test
    fun `removing leaves the settings as they were, byte for byte, and takes the link away`() {
        settings.writeText(EXISTING)
        install.link()
        install.install(CLAUDE)
        install.install(CODEX)

        install.remove()

        assertThat(settings.readText()).isEqualTo(EXISTING)
        assertThat(Files.isSymbolicLink(link)).isFalse()
    }

    @Test
    fun `a hook of another program whose address only resembles this tool's is kept through installing and removing`() {
        val theirs = "http://127.0.0.1:9000/proxy/hook/claude"
        settings.writeText(
            EXISTING.replace(
                "\"type\": \"command\",\n            \"command\": \"/other/tool\"",
                "\"type\": \"http\",\n            \"url\": \"$theirs\""
            )
        )
        val before = settings.readText()

        install.install(CLAUDE)
        assertThat(settings.readText()).contains(theirs)
        install.remove()

        assertThat(settings.readText()).isEqualTo(before)
    }

    @Test
    fun `removing leaves a link to another installation alone`() {
        Files.createSymbolicLink(link, base.resolve("elsewhere"))

        install.remove()

        assertThat(Files.isSymbolicLink(link)).isTrue()
    }

    @Test
    fun `refreshing writes again only the harnesses that are installed`() {
        install.install(CLAUDE)
        settings.writeText(settings.readText().replace("47912", "1"))

        install.refresh()

        assertThat(settings.readText()).contains("\"$URL\"")
        assertThat(Files.readSymbolicLink(link)).isEqualTo(tool)
        assertThat(codexHooks.exists()).isFalse()
    }

    @Test
    fun `refreshing leaves settings without handlers alone`() {
        settings.writeText(EXISTING)

        assertThat(install.refresh()).isEqualTo("")

        assertThat(settings.readText()).isEqualTo(EXISTING)
        assertThat(link.exists()).isFalse()
    }

    @Test
    fun `installing for claude says nothing more is needed when the hooks are new, and nothing when they are as they were`() {
        assertThat(install.install(CLAUDE)).contains("no additional setup")
        assertThat(install.install(CLAUDE)).doesNotContain("no additional setup")
    }

    @Test
    fun `installing for codex says to trust the hooks when they are new or changed, and not when they are as they were`() {
        assertThat(install.install(CODEX)).contains("until you trust them")
        assertThat(install.install(CODEX)).doesNotContain("until you trust them")
        codexHooks.writeText(codexHooks.readText().replace(LAUNCHED, "/somewhere/bin/entangle hook"))
        assertThat(install.install(CODEX)).contains("until you trust them")
    }

    @Test
    fun `claude is told when a subagent ends, and codex is given the hooks it had`() {
        install.install(CLAUDE)
        install.install(CODEX)

        val claude = parseObject(settings.readText())!!.obj("hooks")!!
        val codex = parseObject(codexHooks.readText())!!.obj("hooks")!!

        assertThat(claude.list("SubagentStop").toString()).contains(URL)
        assertThat(codex.keys).containsExactly("SessionStart", "UserPromptSubmit", "PreToolUse", "PostToolUse", "Stop")
    }

    @Test
    fun `codex gets hooks and a server entry in its home, and removing takes both out`() {
        codexConfig.writeText("model = \"x\"\n")

        install.install(CODEX)

        assertThat(codexHooks.readText()).contains("\"mcp_tool\"")
        assertThat(codexHooks.readText()).contains("$LAUNCHED codex")
        assertThat(codexConfig.readText()).contains("[mcp_servers.entangler]")
        assertThat(codexConfig.readText()).contains("exec ~/.entangler/bin/entangle-mcp")
        install.remove()
        assertThat(codexConfig.readText()).isEqualTo("model = \"x\"\n")
        assertThat(codexHooks.exists()).isFalse()
    }

    @Test
    fun `a codex hook that calls the worker's tool fills each field in from the event`() {
        install.install(CODEX)

        val stop = parseObject(codexHooks.readText())!!.obj("hooks")!!.list("Stop").toString()

        assertThat(stop).contains(""""type":"mcp_tool","server":"entangler"""")
        assertThat(stop).contains(
            """"input":{"event":"${'$'}{hook_event_name}","session_id":"${'$'}{session_id}","cwd":"${'$'}{cwd}",""" +
                """"stop_hook_active":"${'$'}{stop_hook_active}","turn_id":"${'$'}{turn_id}"}"""
        )
    }

    @Test
    fun `a codex server entry is written once however often it is installed, and a file that held nothing else is removed with it`() {
        val first = install.install(CODEX)
        val again = install.install(CODEX)

        assertThat(first.lines().take(2)).containsExactly("wrote $codexHooks", "wrote $codexConfig").inOrder()
        assertThat(again).isEqualTo("wrote $codexHooks\nwrote $codexConfig")
        assertThat(occurrences(codexConfig, "[mcp_servers.entangler]")).isEqualTo(1)
        assertThat(codexConfig.readText()).startsWith("# >>> entangler\n")
        assertThat(install.remove()).isEqualTo("cleaned $codexHooks\ncleaned $codexConfig")
        assertThat(codexConfig.exists()).isFalse()
    }

    @Test
    fun `devin gets command hooks under its nested config directory, and removing keeps other settings`() {
        devinConfig.writeText(EXISTING)

        assertThat(install.install(DEVIN)).contains("no additional setup")
        val written = devinConfig.readText()
        assertThat(written).contains("/other/tool")
        assertThat(written).contains("$LAUNCHED devin")
        assertThat(occurrences(devinConfig, "$LAUNCHED devin")).isEqualTo(5)

        install.remove()
        assertThat(devinConfig.readText()).isEqualTo(EXISTING)
    }

    @Test
    fun `antigravity gets a named set of command hooks beside the sets that are there, and removing takes only that set`() {
        val theirs = """{
  "linter": {
    "PostToolUse": [
      {
        "matcher": "run_command",
        "hooks": [
          {
            "command": "/other/tool"
          }
        ]
      }
    ]
  }
}
"""
        agyHooks.writeText(theirs)

        assertThat(install.install(AGY)).isEqualTo("wrote $agyHooks\nAntigravity: no additional setup. New sessions pick the hooks up.")
        val written = parseObject(agyHooks.readText())!!
        val ours = written.obj("entangler")!!
        assertThat(written.keys).containsExactly("linter", "entangler")
        assertThat(ours.keys).containsExactly("SessionStart", "PreInvocation", "PreToolUse", "PostToolUse", "Stop")
        assertThat(
            ours.list("SessionStart").toString()
        ).isEqualTo("""[{"type":"command","command":"$LAUNCHED agy","timeout":15}]""")
        assertThat(ours.list("PreToolUse").toString())
            .isEqualTo(
                """[{"matcher":"write_file|edit_file|run_command","hooks":[{"type":"command","command":"$LAUNCHED agy","timeout":30}]}]"""
            )
        assertThat(
            ours.list("PostToolUse").toString()
        ).isEqualTo("""[{"matcher":"*","hooks":[{"type":"command","command":"$LAUNCHED agy","timeout":5}]}]""")
        val once = agyHooks.readText()
        install.refresh()
        assertThat(agyHooks.readText()).isEqualTo(once)

        assertThat(install.remove()).isEqualTo("cleaned $agyHooks")
        assertThat(agyHooks.readText()).isEqualTo(theirs)
    }

    @Test
    fun `an antigravity hooks file this tool made is removed with its set, and one that is no JSON object is left alone`() {
        install.install(AGY)
        assertThat(agyHooks.exists()).isTrue()
        install.remove()
        assertThat(agyHooks.exists()).isFalse()

        agyHooks.writeText("[]\n")
        assertThat(install.install(AGY)).contains("left $agyHooks alone: it is not a JSON object")
        assertThat(agyHooks.readText()).isEqualTo("[]\n")
    }

    @Test
    fun `a harness that is installed as a file of this tool's own gets the file whole, in a directory made for it`() {
        assertThat(install.install(Extended)).isEqualTo("wrote $extension\nExtended: reload.")

        assertThat(extension.readText()).isEqualTo(EXTENSION)
        assertThat(install.install(Extended)).isEqualTo("wrote $extension")
    }

    @Test
    fun `refreshing writes again a file this tool wrote, whatever follows its first line`() {
        install.install(Extended)
        extension.writeText(EXTENSION.lineSequence().first() + "\nexport default 2;\n")

        install.refresh()

        assertThat(extension.readText()).isEqualTo(EXTENSION)
    }

    @Test
    fun `removing takes away a file this tool wrote`() {
        install.install(Extended)

        assertThat(install.remove()).isEqualTo("cleaned $extension")

        assertThat(extension.exists()).isFalse()
    }

    @Test
    fun `a file in the place of this tool's own that it did not write is left alone by installing, refreshing and removing`() {
        val theirs = "// mine\nexport default 3;\n"
        extension.parent.createDirectories()
        extension.writeText(theirs)

        assertThat(install.install(Extended)).isEqualTo("left $extension alone: this tool did not write it. Move it away to install")
        assertThat(install.refresh()).isEqualTo("")
        assertThat(install.remove()).isEqualTo("")

        assertThat(extension.readText()).isEqualTo(theirs)
    }

    @Test
    fun `pi gets its extension under its agent directory, and it names nothing of where this installation is`() {
        assertThat(install.install(PI)).contains("wrote $piExtension")

        assertThat(piExtension.readText()).isEqualTo(PI.setup.content)
        assertThat(piExtension.readText()).doesNotContain(base.toString())
        install.remove()
        assertThat(piExtension.exists()).isFalse()
    }

    @Test
    fun `OpenCode gets its plugin under its configuration directory, and it names nothing of where this installation is`() {
        assertThat(install.install(OPENCODE)).contains("wrote $openCodePlugin")

        assertThat(openCodePlugin.readText()).isEqualTo(OPENCODE.setup.content)
        assertThat(openCodePlugin.readText()).doesNotContain(base.toString())
        install.remove()
        assertThat(openCodePlugin.exists()).isFalse()
    }

    @Test
    fun `OpenCode's plugin is written again when it is not what this build ships, and one that is another's is left alone`() {
        install.install(OPENCODE)
        openCodePlugin.writeText(OPENCODE.setup.content!!.lineSequence().first() + "\nexport default 0;\n")

        install.refresh()

        assertThat(openCodePlugin.readText()).isEqualTo(OPENCODE.setup.content)
        openCodePlugin.writeText("export default 0;\n")
        assertThat(install.install(OPENCODE)).contains("left $openCodePlugin alone: this tool did not write it")
        install.remove()
        assertThat(openCodePlugin.readText()).isEqualTo("export default 0;\n")
    }

    @Test
    fun `settings with comments or a trailing comma are left alone, and installing says that they would be lost`() {
        val commented = "{\n  // mine\n  \"theme\": \"dark\",\n}\n"
        devinConfig.writeText(commented)

        val said = install.install(DEVIN)

        assertThat(said).contains("left $devinConfig alone: it has comments or trailing commas, which writing it again would lose")
        assertThat(devinConfig.readText()).isEqualTo(commented)
    }

    @Test
    fun `the launcher is told each variable a harness gives the hooks it runs, with that harness`() {
        assertThat(given(HARNESSES)).isEqualTo("DEVIN_PROJECT_DIR devin\n")
        assertThat(given(listOf(CLAUDE, CODEX))).isEmpty()
    }

    @Test
    fun `a harness with no settings directory is said to be missing`() {
        val bare = Install(homeAt(tool), base.resolve("nobody").createDirectories(), HARNESSES)

        assertThat(bare.install(CLAUDE)).contains("found no Claude Code settings directory")
        assertThat(bare.install(CODEX)).contains("found no Codex settings directory")
        assertThat(bare.install(DEVIN)).contains("found no Devin settings directory")
        assertThat(bare.install(OPENCODE)).contains("found no OpenCode settings directory")
        assertThat(bare.install(PI)).contains("found no pi settings directory")
    }

    @Test
    fun `settings that are no JSON object are left alone, and installing says so`() {
        settings.writeText("[\"not\", \"settings\"]\n")

        val said = install.install(CLAUDE)

        assertThat(said).contains("left $settings alone: it is not a JSON object")
        assertThat(settings.readText()).isEqualTo("[\"not\", \"settings\"]\n")
        assertThat(second.readText()).contains("\"$URL\"")
    }

    @Test
    fun `a handler of a shape this tool does not write is kept through installing and removing`() {
        settings.writeText(EXISTING.replace("\"type\": \"command\"", "\"type\": [\"command\"]").replace("\"/other/tool\"", "7"))
        val before = settings.readText()

        install.install(CLAUDE)
        val installed = settings.readText()
        install.remove()

        assertThat(before).contains("\"command\": 7")
        assertThat(installed).contains("\"$URL\"")
        assertThat(parseObject(settings.readText())).isEqualTo(parseObject(before))
    }
}
