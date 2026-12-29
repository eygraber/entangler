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

package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val CLAUDE = Headless("claude", null, null, tools = "Bash", budget = "1.00")
private val CODEX = Headless("codex", null, null, tools = "Bash", budget = "1.00")
private const val ROOTS = "[\"/home/dev/.gradle\", \"/home/dev/.android\", \"/home/dev/.kotlin\"]"

class AgentsTest {
    @Test
    fun `Claude Code is run headless on haiku with its tools and budget, printing its events`() {
        assertThat(CLAUDE.words("Do it."))
            .containsExactly(
                "claude", "-p", "Do it.", "--strict-mcp-config", "--model", "haiku", "--allowedTools", "Bash", "--output-format", "stream-json",
                "--verbose", "--no-session-persistence", "--max-budget-usd", "1.00",
            )
            .inOrder()
    }

    @Test
    fun `Claude Code is run with the executable and on the model that are named`() {
        val named = CLAUDE.copy(command = "claude-alt", model = "sonnet", tools = "Bash,Read", budget = "15")

        assertThat(named.words("Do it."))
            .containsExactly(
                "claude-alt", "-p", "Do it.", "--strict-mcp-config", "--model", "sonnet", "--allowedTools", "Bash,Read", "--output-format",
                "stream-json", "--verbose", "--no-session-persistence", "--max-budget-usd", "15",
            )
            .inOrder()
    }

    @Test
    fun `Claude Code is given nothing of a sandbox, a directory or what is writable`() {
        val elsewhere = CLAUDE.copy(sandbox = "danger-full-access", directory = "/work/repo", writable = "/home/dev")

        assertThat(elsewhere.words("Do it.")).isEqualTo(CLAUDE.words("Do it."))
    }

    @Test
    fun `Devin is run headless with every tool call approved, in a directory it was not told to trust`() {
        val devin = Headless("devin", null, null, tools = "Bash", budget = "1.00")

        assertThat(devin.words("Do it."))
            .containsExactly("devin", "-p", "Do it.", "--permission-mode", "dangerous", "--respect-workspace-trust", "false")
            .inOrder()
        assertThat(devin.copy(command = "devin-alt", model = "opus").words("Do it.").takeLast(2)).containsExactly("--model", "opus").inOrder()
        assertThat(devin.copy(command = "devin-alt").words("Do it.").first()).isEqualTo("devin-alt")
    }

    @Test
    fun `Antigravity is run headless in its auto mode, printing its events`() {
        val agy = Headless("agy", null, null, tools = "Bash", budget = "1.00")

        assertThat(agy.words("Do it.")).containsExactly("agy", "-p", "Do it.", "--mode", "auto", "--output-format", "stream-json").inOrder()
        assertThat(agy.copy(command = "agy-alt", model = "m").words("Do it."))
            .containsExactly("agy-alt", "-p", "Do it.", "--mode", "auto", "--output-format", "stream-json", "--model", "m")
            .inOrder()
    }

    @Test
    fun `OpenCode is run headless with a server of its own, approving its tool calls and printing its events`() {
        val openCode = Headless("opencode", null, null, tools = "Bash", budget = "1.00")

        assertThat(openCode.words("Do it.")).containsExactly("opencode", "run", "--standalone", "--auto", "--format", "json", "Do it.").inOrder()
        assertThat(openCode.copy(command = "opencode-alt", model = "anthropic/m").words("Do it."))
            .containsExactly("opencode-alt", "run", "--standalone", "--auto", "--format", "json", "--model", "anthropic/m", "Do it.")
            .inOrder()
    }

    @Test
    fun `pi is run headless without a saved session, printing its events`() {
        val pi = Headless("pi", null, null, tools = "Bash", budget = "1.00")

        assertThat(pi.words("Do it.")).containsExactly("pi", "-p", "Do it.", "--mode", "json", "--no-session").inOrder()
        assertThat(pi.copy(command = "pi-alt", model = "anthropic/m").words("Do it."))
            .containsExactly("pi-alt", "-p", "Do it.", "--mode", "json", "--no-session", "--model", "anthropic/m")
            .inOrder()
    }

    @Test
    fun `Codex is run headless on its own choice of model, writing only in its workspace, with the prompt last`() {
        assertThat(CODEX.words("Do it.")).containsExactly("codex", "exec", "--json", "--ephemeral", "-s", "workspace-write", "Do it.").inOrder()
    }

    @Test
    fun `Codex is run with the executable and on the model that are named`() {
        assertThat(CODEX.copy(command = "codex-alt", model = "gpt-5").words("Do it."))
            .containsExactly("codex-alt", "exec", "--json", "--ephemeral", "-s", "workspace-write", "-m", "gpt-5", "Do it.")
            .inOrder()
    }

    @Test
    fun `Codex in a directory need not be in a repository, and is given the network and the build caches that are writable`() {
        val session = CODEX.copy(model = "m-1", directory = "/work/repo", writable = "/home/dev")

        assertThat(session.words("Do it."))
            .containsExactly(
                "codex", "exec", "--json", "--ephemeral", "--skip-git-repo-check", "-s", "workspace-write", "-m", "m-1", "-c",
                "sandbox_workspace_write.network_access=true", "-c", "sandbox_workspace_write.writable_roots=$ROOTS", "-C", "/work/repo",
                "Do it.",
            )
            .inOrder()
    }

    @Test
    fun `Codex with the whole machine is given its sandbox and nothing more`() {
        val session = CODEX.copy(model = "m-1", sandbox = "danger-full-access", directory = "/work/repo")

        assertThat(session.words("Do it."))
            .containsExactly(
                "codex", "exec", "--json", "--ephemeral", "--skip-git-repo-check", "-s", "danger-full-access", "-m", "m-1", "-C", "/work/repo",
                "Do it.",
            )
            .inOrder()
    }

    @Test
    fun `a hook event names its session, its directory and itself, and the shell command when it is for one`() {
        assertThat(hookEvent("session-1", "/repositories/todo", "SessionStart").print())
            .isEqualTo("""{"hook_event_name":"SessionStart","session_id":"session-1","cwd":"/repositories/todo"}""")
        assertThat(hookEvent("s", "/w", "PreToolUse", "git status").print())
            .isEqualTo(
                """{"hook_event_name":"PreToolUse","session_id":"s","cwd":"/w","tool_name":"Bash","tool_input":{"command":"git status"}}"""
            )
    }
}
