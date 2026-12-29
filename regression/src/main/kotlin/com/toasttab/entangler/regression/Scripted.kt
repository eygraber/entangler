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

import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.refusal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * What a model that is no model says, turn by turn, to the session `agent-session` runs, as fixtures of llmposter, which
 * answers Claude Code in a model's place. The session writes the scratch file with what the analyzers object to and says it is
 * done. The turn after that is answered only when the request carries what entangler holds a stop with, that the file has
 * findings, upon which the script writes the file the analyzers pass. A request without it is answered by no fixture, and the
 * session fails.
 */
internal fun script(): JsonObject {
    val held = "\$..[?search(@.text, 'static-analysis findings from this session') && search(@.text, '${Scratch.NAME}')]"
    return buildJsonObject {
        putJsonArray("fixtures") {
            add(turn("", "written", null, shell(written(Scratch.PROBLEMS), "Write the class")))
            add(turn("written", "stopped", null, said("The file is written.")))
            add(turn("stopped", "fixed", held, shell(written(Scratch.CLEAN), "Write the class the analyzers pass")))
            add(turn("fixed", "fixed", null, said("The file passes static analysis.")))
        }
    }
}

/** The shell command that leaves the scratch file holding [content]. */
internal fun written(content: String): String =
    "cat > ${Scratch.RELATIVE} <<'$HEREDOC'\n$content$HEREDOC"

private fun turn(from: String, to: String, carrying: String?, response: JsonObject): JsonObject =
    buildJsonObject {
        put("provider", "anthropic")
        putJsonObject("match") {
            put("tool_schema", SHELL)
            carrying?.let { put("body_jsonpath", it) }
        }
        putJsonObject("scenario") {
            put("name", SCENARIO)
            put("required_state", from)
            put("set_state", to)
        }
        put("response", response)
    }

private fun shell(command: String, description: String): JsonObject =
    buildJsonObject {
        putJsonArray("tool_calls") {
            add(
                buildJsonObject {
                    put("name", SHELL)
                    putJsonObject("arguments") {
                        put("command", command)
                        put("description", description)
                    }
                }
            )
        }
    }

private fun said(text: String): JsonObject =
    buildJsonObject { put("content", text) }

/**
 * The settings of an empty Claude Code home whose only hooks are entangler's, as [theirs], the settings of a home entangler is
 * installed for, hold them, but sent to the installation with [launcher] whose worker takes hooks on [port]. Null when
 * [theirs] hold none.
 */
internal fun scriptedSettings(theirs: JsonObject, launcher: Path, port: Int): JsonObject? {
    val hooks =
        (theirs["hooks"] as? JsonObject)
            .orEmpty()
            .mapValues { (_, groups) -> (groups as? JsonArray).orEmpty().mapNotNull { group -> ours(group as? JsonObject, launcher, port) } }
            .filterValues { it.isNotEmpty() }
            .mapValues { JsonArray(it.value) }
    return if (hooks.isEmpty()) null else JsonObject(mapOf("hooks" to JsonObject(hooks)))
}

private fun ours(group: JsonObject?, launcher: Path, port: Int): JsonObject? {
    val handlers =
        (group?.get("hooks") as? JsonArray).orEmpty().mapNotNull { handler ->
            val held = handler as? JsonObject ?: return@mapNotNull null
            val command = (held["command"] as? JsonPrimitive)?.content
            val url = (held["url"] as? JsonPrimitive)?.content
            when {
                command != null && HOOK_COMMAND in command ->
                    JsonObject(held + ("command" to JsonPrimitive("$launcher$HOOK_COMMAND${command.substringAfter(HOOK_COMMAND)}")))

                url != null && url.endsWith(HOOK_URL) -> JsonObject(held + ("url" to JsonPrimitive("http://127.0.0.1:$port$HOOK_URL")))

                else -> null
            }
        }
    return if (group == null || handlers.isEmpty()) null else JsonObject(group + ("hooks" to JsonArray(handlers)))
}

/**
 * The environment a scripted session runs in: [theirs] without what signs a session in elsewhere, with its home at [home], the
 * model's address [origin], a key that is no key and nothing sent but what the session asks the model.
 */
internal fun scriptedEnvironment(theirs: Map<String, String>, home: Path, origin: String): Map<String, String> =
    theirs - SIGN_INS +
        mapOf(
            "CLAUDE_CONFIG_DIR" to home.toString(),
            "ANTHROPIC_BASE_URL" to origin,
            "ANTHROPIC_API_KEY" to "dummy",
            "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC" to "1",
            "CLAUDE_CODE_MAX_RETRIES" to "0",
        )

/**
 * llmposter, started from [executable] to answer with [script] on a port of this machine that was free, and stopped when
 * closed. It writes its fixtures and what it logs of each request under [directory].
 */
internal class ScriptedModel(
    executable: Path,
    directory: Path,
    script: JsonObject
) : AutoCloseable {
    private val port = ServerSocket(0).use { it.localPort }
    private val process: Process

    /** Where the model answers. */
    val origin = "http://127.0.0.1:$port"

    init {
        directory.createDirectories()
        val fixtures = directory.resolve("fixtures.yaml")
        fixtures.writeText(script.toString())
        val command = listOf(executable.toString(), "--fixtures", fixtures.toString(), "--port", port.toString(), "--verbose", "--diagnostics")
        process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(directory.resolve(LOG).toFile()).start()
        if (!healthy()) {
            close()
            throw refusal("$executable did not answer on $origin: see ${directory.resolve(LOG)}")
        }
    }

    private fun healthy(): Boolean {
        val client = HttpClient.newHttpClient()
        val request = HttpRequest.newBuilder(URI.create("$origin/health")).timeout(POLL).build()
        val deadline = System.nanoTime() + STARTS.toNanos()
        while (System.nanoTime() < deadline && process.isAlive) {
            val answered = runCatching { client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == OK }.getOrDefault(false)
            if (answered) {
                return true
            }
            Thread.sleep(POLL.toMillis())
        }
        return false
    }

    override fun close() {
        process.destroy()
        process.waitFor()
    }
}

/** Makes [directory] an empty Claude Code home with [settings] alone. */
internal fun scriptedHome(directory: Path, settings: JsonObject) {
    deleteTree(directory)
    directory.createDirectories()
    directory.resolve("settings.json").writeText(settings.toString())
}

/** The settings of the Claude Code home entangler is installed for, which [environment] names or is `.claude` under [userHome]. */
internal fun installedSettings(environment: Map<String, String>, userHome: String): Path =
    Path.of(environment["CLAUDE_CONFIG_DIR"] ?: "$userHome/.claude").resolve("settings.json")

private const val SHELL = "Bash"
private const val SCENARIO = "agent-session"
private const val HEREDOC = "ENTANGLER_REGRESSION"
private const val HOOK_COMMAND = " hook claude"
private const val HOOK_URL = "/hook/claude"
private const val LOG = "llmposter.log"
private const val OK = 200
private val SIGN_INS = setOf("ANTHROPIC_AUTH_TOKEN", "CLAUDE_CODE_USE_BEDROCK", "CLAUDE_CODE_USE_VERTEX", "CLAUDE_CODE_OAUTH_TOKEN")
private val STARTS = Duration.ofSeconds(20)
private val POLL = Duration.ofMillis(100)
