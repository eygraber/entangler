package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.cli.Install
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

class InstallTest {
    private val base: Path = Files.createTempDirectory("install").toRealPath()
    private val user = base.resolve("user")
    private val tool = base.resolve("tool").createDirectories()
    private val install = Install(Home(tool), 47912, user)
    private val settings = user.resolve(".claude/settings.json")
    private val direct = user.resolve(".claude-second/settings.json")
    private val codexHooks = user.resolve(".codex/hooks.json")
    private val codexConfig = user.resolve(".codex/config.toml")
    private val link = user.resolve(".entangler")

    init {
        listOf(".claude", ".claude-second", ".claude2", ".codex").forEach { user.resolve(it).createDirectories() }
    }

    private fun occurrences(file: Path, text: String): Int =
        Regex(Regex.escape(text)).findAll(file.readText()).count()

    @Test
    fun `installing for claude writes every install's settings and keeps what they held`() {
        settings.writeText(EXISTING)

        install.claude()

        val written = settings.readText()
        assertThat(written).contains("/other/tool")
        assertThat(written).contains("Bash(ls)")
        assertThat(written).contains("\"$URL\"")
        assertThat(written).contains("$LAUNCHED claude")
        assertThat(written).contains("Edit|Write|MultiEdit|Bash")
        assertThat(direct.readText()).contains("\"$URL\"")
        assertThat(user.resolve(".claude2/settings.json").exists()).isFalse()
    }

    @Test
    fun `what is written names no token and nothing of where this installation is`() {
        install.claude()
        install.codex()

        listOf(settings, codexHooks, codexConfig).forEach { assertThat(it.readText()).doesNotContain(base.toString()) }
        assertThat(occurrences(settings, "/hook/claude\"")).isEqualTo(3)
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
        assertThat(Install(Home(link), 47912, user).link()).isNull()
    }

    @Test
    fun `installing twice does not duplicate handlers`() {
        install.claude()
        install.claude()

        assertThat(occurrences(settings, URL)).isEqualTo(3)
        assertThat(occurrences(settings, "$LAUNCHED claude")).isEqualTo(2)
    }

    @Test
    fun `hooks installed with a token, a path to the launcher or its old name are replaced`() {
        install.claude()
        settings.writeText(
            settings.readText().replace("$URL\"", "$URL/0123abcd\"").replaceFirst(LAUNCHED, "/somewhere/entangler/bin/entangle hook")
                .replace(LAUNCHED, "/somewhere/entangler/bin/entangler hook")
        )

        install.claude()

        assertThat(settings.readText()).doesNotContain("/somewhere/")
        assertThat(settings.readText()).doesNotContain("0123abcd")
        assertThat(occurrences(settings, "$LAUNCHED claude")).isEqualTo(2)
        assertThat(occurrences(settings, "$URL\"")).isEqualTo(3)
    }

    @Test
    fun `removing leaves the settings as they were, byte for byte, and takes the link away`() {
        settings.writeText(EXISTING)
        install.link()
        install.claude()
        install.codex()

        install.remove()

        assertThat(settings.readText()).isEqualTo(EXISTING)
        assertThat(Files.isSymbolicLink(link)).isFalse()
    }

    @Test
    fun `removing leaves a link to another installation alone`() {
        Files.createSymbolicLink(link, base.resolve("elsewhere"))

        install.remove()

        assertThat(Files.isSymbolicLink(link)).isTrue()
    }

    @Test
    fun `refreshing writes again only the harnesses that are installed`() {
        install.claude()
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
        assertThat(install.claude()).contains("no further setup")
        assertThat(install.claude()).doesNotContain("no further setup")
    }

    @Test
    fun `installing for codex says to trust the hooks when they are new or changed, and not when they are as they were`() {
        assertThat(install.codex()).contains("trust these hooks")
        assertThat(install.codex()).doesNotContain("trust these hooks")
        codexHooks.writeText(codexHooks.readText().replace(LAUNCHED, "/somewhere/bin/entangle hook"))
        assertThat(install.codex()).contains("trust these hooks")
    }

    @Test
    fun `codex gets hooks and a server entry in its home, and removing takes both out`() {
        codexConfig.writeText("model = \"x\"\n")

        install.codex()

        assertThat(codexHooks.readText()).contains("\"mcp_tool\"")
        assertThat(codexHooks.readText()).contains("$LAUNCHED codex")
        assertThat(codexConfig.readText()).contains("[mcp_servers.entangler]")
        assertThat(codexConfig.readText()).contains("exec ~/.entangler/bin/entangle-mcp")
        install.remove()
        assertThat(codexConfig.readText()).isEqualTo("model = \"x\"\n")
        assertThat(codexHooks.exists()).isFalse()
    }

    @Test
    fun `a harness with no settings directory is said to be missing`() {
        val bare = Install(Home(tool), 47912, base.resolve("nobody").createDirectories())

        assertThat(bare.claude()).contains("found no Claude Code settings directory")
        assertThat(bare.codex()).contains("found no Codex settings directory")
    }

    @Test
    fun `an installation made for chosen repositories moves to one for every session`() {
        val repo = base.resolve("repo")
        val worktree = base.resolve("worktree")
        repo.resolve(".git/worktrees/one").createDirectories()
        repo.resolve(".git/worktrees/one/gitdir").writeText("$worktree/.git\n")
        listOf(repo.resolve(".claude"), repo.resolve(".codex"), worktree.resolve(".codex"), tool.resolve("var/run")).forEach {
            it.createDirectories()
        }
        val local = repo.resolve(".claude/settings.local.json")
        local.writeText(
            """{"permissions":{"allow":["Bash(ls)"]},"hooks":{"Stop":[{"hooks":[{"type":"http","url":"$URL/0123abcd"}]}]}}"""
        )
        repo.resolve(".codex/hooks.json").writeText(
            """{"hooks":{"Stop":[{"hooks":[{"type":"mcp_tool","server":"entangler","tool":"static_analysis"}]}]}}"""
        )
        val server = "# >>> entangler\n[mcp_servers.entangler]\ncommand = \"$tool/bin/entangle-mcp\"\n# <<< entangler\n"
        listOf(repo, worktree).forEach { it.resolve(".codex/config.toml").writeText(server) }
        tool.resolve("var/repos.json").writeText("""[{"root":"$repo"}]""")
        tool.resolve("var/run/token").writeText("0123abcd")

        install.migrate()

        assertThat(parseObject(local.readText())).isEqualTo(parseObject("""{"permissions":{"allow":["Bash(ls)"]}}"""))
        assertThat(repo.resolve(".codex").exists()).isFalse()
        assertThat(worktree.resolve(".codex").exists()).isFalse()
        assertThat(tool.resolve("var/repos.json").exists()).isFalse()
        assertThat(tool.resolve("var/run/token").exists()).isFalse()
        assertThat(settings.readText()).contains("\"$URL\"")
        assertThat(codexHooks.readText()).contains("$LAUNCHED codex")
        assertThat(Files.readSymbolicLink(link)).isEqualTo(tool)
    }

    @Test
    fun `only the harnesses a repository was set up for move`() {
        val repo = base.resolve("repo")
        repo.resolve(".claude").createDirectories()
        repo.resolve(".claude/settings.local.json").writeText("""{"hooks":{"Stop":[{"hooks":[{"type":"http","url":"$URL/0123abcd"}]}]}}""")
        tool.resolve("var").createDirectories()
        tool.resolve("var/repos.json").writeText("""[{"root":"$repo"}]""")

        install.migrate()

        assertThat(repo.resolve(".claude").exists()).isFalse()
        assertThat(settings.readText()).contains("\"$URL\"")
        assertThat(codexHooks.exists()).isFalse()
    }

    @Test
    fun `an installation that was never made for a repository has nothing to move`() {
        assertThat(install.migrate()).isEqualTo("")

        assertThat(settings.exists()).isFalse()
        assertThat(link.exists()).isFalse()
    }
}
