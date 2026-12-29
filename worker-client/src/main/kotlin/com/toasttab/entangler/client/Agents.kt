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

import com.toasttab.entangler.harness.HookPayload
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * A headless agent session to start: its [harness], `claude`, `codex`, `devin`, `agy`, `pi` or `opencode`, the harness's
 * executable [command], by default its name, and the [model] it runs on, by default haiku for Claude Code and the harness's own
 * choice for the others.
 *
 * Devin approves every tool call itself and runs in a directory it was not told to trust, as a session nobody watches has to.
 * Antigravity runs in its `auto` mode, which lets it run shell commands, and prints its events. pi asks nobody before it runs
 * a tool, prints its events and saves no session. OpenCode runs with a server of its own, approves what its settings do not
 * deny, and prints its events.
 *
 * Claude Code is allowed its [tools] and to spend [budget] dollars. Codex runs in its [sandbox], in [directory] whether or not
 * that is a repository when one is named, and may use the network and write the build caches under the home [writable] when
 * one is named.
 */
data class Headless(
    val harness: String,
    val command: String?,
    val model: String?,
    val tools: String,
    val budget: String,
    val sandbox: String = "workspace-write",
    val directory: String? = null,
    val writable: String? = null,
) {
    /** The command line that starts the session with [prompt]. */
    fun words(prompt: String): List<String> {
        val chosen = model?.let { listOf("--model", it) }.orEmpty()
        when (harness) {
            "claude" ->
                return listOf(command ?: "claude", "-p", prompt, "--strict-mcp-config", "--model", model ?: "haiku") +
                    listOf("--allowedTools", tools, "--output-format", "stream-json", "--verbose") +
                    listOf("--no-session-persistence", "--max-budget-usd", budget)

            "devin" ->
                return listOf(command ?: "devin", "-p", prompt, "--permission-mode", "dangerous", "--respect-workspace-trust", "false") + chosen

            "agy" -> return listOf(command ?: "agy", "-p", prompt, "--mode", "auto", "--output-format", "stream-json") + chosen

            "pi" -> return listOf(command ?: "pi", "-p", prompt, "--mode", "json", "--no-session") + chosen

            "opencode" -> return listOf(command ?: "opencode", "run", "--standalone", "--auto", "--format", "json") + chosen + prompt
        }
        val caches =
            writable?.let { home ->
                val roots = CACHES.joinToString(", ", "[", "]") { Json.encodeToString(String.serializer(), "$home/$it") }
                listOf("-c", "sandbox_workspace_write.network_access=true", "-c", "sandbox_workspace_write.writable_roots=$roots")
            }
        return listOf(command ?: "codex", "exec", "--json", "--ephemeral") +
            listOfNotNull("--skip-git-repo-check".takeIf { directory != null }) +
            listOf("-s", sandbox) +
            model?.let { listOf("-m", it) }.orEmpty() +
            caches.orEmpty() +
            directory?.let { listOf("-C", it) }.orEmpty() +
            prompt
    }
}

/**
 * The hook event [name] of the session with the id [session] that was started in [cwd], as a harness sends it: for the shell
 * [command] when one is given.
 */
fun hookEvent(session: String, cwd: String, name: String, command: String? = null): HookPayload =
    HookPayload(
        hookEventName = name,
        sessionId = session,
        cwd = cwd,
        toolName = command?.let { "Bash" },
        toolInput = command?.let { Json.encodeToJsonElement(ShellInput.serializer(), ShellInput(it)) },
    )

@Serializable
private class ShellInput(
    val command: String
)

private val CACHES = listOf(".gradle", ".android", ".kotlin")
