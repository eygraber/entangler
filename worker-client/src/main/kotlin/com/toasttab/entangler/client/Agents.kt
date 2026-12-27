package com.toasttab.entangler.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * A headless agent session to start: its [harness], `claude` or `codex`, the harness's executable, by default its name, and the
 * [model] it runs on, by default haiku for Claude Code and Codex's own choice.
 *
 * Claude Code is allowed its [tools] and to spend [budget] dollars, and is given its model before its other options when
 * [modelFirst]. Codex runs in its [sandbox], in [directory] whether or not that is a repository when one is named, and may
 * use the network and write the build caches under the home [writable] when one is named.
 */
data class Headless(
    val harness: String,
    val command: String?,
    val model: String?,
    val tools: String,
    val budget: String,
    val modelFirst: Boolean = false,
    val sandbox: String = "workspace-write",
    val directory: String? = null,
    val writable: String? = null,
) {
    /** The command line that starts the session with [prompt]. */
    fun words(prompt: String): List<String> {
        if (harness == "claude") {
            val chosen = listOf("--model", model ?: "haiku")
            val strict = listOf("--strict-mcp-config")
            return listOf(command ?: "claude", "-p", prompt) + (if (modelFirst) chosen + strict else strict + chosen) +
                listOf("--allowedTools", tools, "--output-format", "stream-json", "--verbose") +
                listOf("--no-session-persistence", "--max-budget-usd", budget)
        }
        val caches =
            writable?.let { home ->
                val roots = CACHES.joinToString(", ", "[", "]") { JsonPrimitive("$home/$it").toString() }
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
fun hookEvent(session: String, cwd: String, name: String, command: String? = null): JsonObject =
    buildJsonObject {
        put("session_id", session)
        put("cwd", cwd)
        put("hook_event_name", name)
        if (command != null) {
            put("tool_name", "Bash")
            putJsonObject("tool_input") { put("command", command) }
        }
    }

private val CACHES = listOf(".gradle", ".android", ".kotlin")
