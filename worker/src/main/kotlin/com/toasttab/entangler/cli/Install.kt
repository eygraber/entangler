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

package com.toasttab.entangler.cli

import com.toasttab.entangler.Home
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Handler
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.Http
import com.toasttab.entangler.harness.McpTool
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.transport.HOOK_PATH
import com.toasttab.entangler.transport.MCP_TOOL
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Writes and removes the hook configuration that points every session of a harness at the worker. A harness keeps its settings in
 * a directory under the person's home, or in one named after it with a suffix where the person runs more than one install. What
 * is written names the launcher through `~/.entangler`, a link to this installation, so it reads the same on every machine. Only
 * handlers this tool wrote are touched.
 *
 * @param userHome the person's home directory
 * @param harnesses every harness this tool can be installed for
 */
internal class Install(
    private val home: Home,
    private val userHome: Path,
    private val harnesses: List<Harness>,
) {
    @OptIn(ExperimentalSerializationApi::class)
    private val pretty =
        Json {
            prettyPrint = true
            prettyPrintIndent = "  "
        }
    private val origin = "http://127.0.0.1:${home.port}"
    private val link = userHome.resolve(".entangler")

    /** The addresses this tool's HTTP hooks post to, on whichever port an installation listened. */
    private val ourUrl =
        Regex("http://127\\.0\\.0\\.1:\\d+" + Regex.escape(HOOK_PATH) + harnesses.joinToString("|", "(", ")") { Regex.escape(it.name) })

    /**
     * Points `~/.entangler` at this installation.
     *
     * @return why it could not, or null when it did
     */
    fun link(): String? {
        if (Files.isSymbolicLink(link)) {
            if (Files.readSymbolicLink(link) == home.root) {
                return null
            }
            link.deleteIfExists()
        } else if (link.exists()) {
            return if (link.toRealPath() == home.root.toRealPath()) null else "$link is in the way: it is not a link to an installation"
        }
        Files.createSymbolicLink(link, home.root)
        return null
    }

    /**
     * Adds [harness]'s handlers to the hooks of each of its installs, and its server entry where it has one. The result ends with
     * what the person is to know when the hooks are not as they were.
     */
    fun install(harness: Harness): String {
        val setup = harness.setup
        val directories = homes(setup).ifEmpty { return "found no ${harness.title} settings directory in $userHome" }
        val files = directories.map { it.resolve(setup.file) }
        val before = files.map(::content)
        val written =
            directories.flatMap { directory ->
                val hooks =
                    rewrite(directory.resolve(setup.file), "wrote") { kept ->
                        kept +
                            setup.hooks.associate { it.moment.label to group(it.matcher, handler(harness, it.handler)) }
                                .mapValues { (event, ours) -> JsonArray(kept[event].orEmpty() + ours) }
                    }
                listOf(hooks) + listOfNotNull(setup.server?.let { register(directory.resolve(it.file), it.entry) })
            }
        return (written + listOfNotNull(setup.changed.takeIf { files.map(::content) != before })).joinToString("\n")
    }

    /** Takes this tool's handlers and server entries out of every harness's settings, and its link away. */
    fun remove(): String {
        val hooks =
            harnesses.flatMap { harness ->
                homes(harness.setup).map { it.resolve(harness.setup.file) }.filter(::holdsOurs).map { clean(it, harness.setup.owned) }
            }
        val servers =
            harnesses.flatMap { harness ->
                harness.setup.server?.let { server -> homes(harness.setup).mapNotNull { unregister(it.resolve(server.file)) } }.orEmpty()
            }
        if (Files.isSymbolicLink(link) && Files.readSymbolicLink(link) == home.root) {
            link.deleteIfExists()
        }
        return (hooks + servers).joinToString("\n")
    }

    /** Writes again the configuration of each harness that has this tool's handlers, so they are the ones this build installs. */
    fun refresh(): String {
        val installed = harnesses.filter { harness -> homes(harness.setup).any { holdsOurs(it.resolve(harness.setup.file)) } }
        if (installed.isEmpty()) {
            return ""
        }
        return (listOfNotNull(link()) + installed.map(::install)).joinToString("\n")
    }

    /**
     * The directories of a harness's installs: the one its setup names, and for one directly in the home directory any named
     * after it with a suffix.
     */
    private fun homes(setup: Setup): List<Path> {
        val target = userHome.resolve(setup.directory)
        if (target.parent != userHome) {
            return listOf(target).filter { it.isDirectory() }
        }
        return runCatching { userHome.listDirectoryEntries() }.getOrDefault(emptyList())
            .filter { it.isDirectory() && (it.name == target.name || it.name.startsWith("${target.name}-")) }.sorted()
    }

    private fun content(file: Path): String? =
        file.takeIf { it.exists() }?.readText()

    private fun holdsOurs(file: Path): Boolean {
        val groups = content(file)?.let(::parseObject)?.obj("hooks")?.values.orEmpty().flatMap { (it as? JsonArray).orEmpty() }
        return groups.any { group -> (group as? JsonObject)?.list("hooks").orEmpty().any(::ours) }
    }

    /**
     * Takes this tool's handlers out of [file].
     *
     * @param discard whether to remove the file when that leaves nothing in it, which is right for a file this tool made
     */
    private fun clean(file: Path, discard: Boolean): String {
        val result = rewrite(file, "cleaned") { hooks -> hooks }
        if (discard && content(file)?.let(::parseObject)?.isEmpty() == true) {
            file.deleteIfExists()
        }
        return result
    }

    /** Puts [entry] into [file] between this tool's marks, in place of one that is there. */
    private fun register(file: Path, entry: String): String {
        file.writeText("${content(file)?.let(::strip).orEmpty()}$TOML_BEGIN\n$entry\n$TOML_END\n")
        return "wrote $file"
    }

    /** Takes this tool's server entry out of [file], and the file away when it held nothing else. Null when it holds no entry. */
    private fun unregister(file: Path): String? {
        val toml = content(file)?.takeIf { TOML_BEGIN in it } ?: return null
        val left = strip(toml)
        if (left.isBlank()) {
            file.deleteIfExists()
        } else {
            file.writeText(left)
        }
        return "cleaned $file"
    }

    /** Drops this tool's handlers from [file], applies [add] to what is left, and writes the result. Says that it [did] so. */
    private fun rewrite(file: Path, did: String, add: (Map<String, JsonArray>) -> Map<String, JsonArray>): String {
        val settings = if (file.exists()) {
            parseObject(
                file.readText()
            ) ?: return "left $file alone: it is not a JSON object"
        } else {
            JsonObject(emptyMap())
        }
        val kept =
            settings.obj("hooks").orEmpty().mapValues { (_, groups) ->
                JsonArray(
                    (groups as? JsonArray).orEmpty().mapNotNull { group ->
                        val handlers = (group as? JsonObject)?.list("hooks").orEmpty().filterNot(::ours)
                        if (group !is JsonObject || handlers.isEmpty()) null else JsonObject(group + ("hooks" to JsonArray(handlers)))
                    }
                )
            }.filterValues { it.isNotEmpty() }
        val hooks = add(kept)
        val result = if (hooks.isEmpty()) settings - "hooks" else settings + ("hooks" to JsonObject(hooks))
        file.parent.createDirectories()
        file.writeText(pretty.encodeToString(JsonObject.serializer(), JsonObject(result)) + "\n")
        return "$did $file"
    }

    private fun ours(handler: JsonElement): Boolean {
        val fields = handler as? JsonObject ?: return false
        return fields.str("url")?.let(ourUrl::matches) == true || fields.str("command")?.startsWith("$LAUNCHER hook ") == true ||
            fields.str("server") == "entangler"
    }

    private fun group(matcher: String?, handler: JsonObject): JsonArray =
        buildJsonArray {
            addJsonObject {
                if (matcher != null) {
                    put("matcher", matcher)
                }
                putJsonArray("hooks") { add(handler) }
            }
        }

    private fun handler(harness: Harness, handler: Handler): JsonObject =
        buildJsonObject {
            when (handler) {
                is Command -> {
                    put("type", "command")
                    put("command", listOfNotNull(LAUNCHER, "hook", harness.name, handler.directory).joinToString(" "))
                }

                is Http -> {
                    put("type", "http")
                    put("url", "$origin$HOOK_PATH${harness.name}")
                }

                is McpTool -> {
                    put("type", "mcp_tool")
                    put("server", "entangler")
                    put("tool", MCP_TOOL)
                    putJsonObject("input") {
                        put("event", "\${hook_event_name}")
                        (listOf("session_id", "cwd") + handler.fields).forEach { put(it, "\${$it}") }
                    }
                }
            }
            put("timeout", handler.timeout)
        }

    private fun strip(toml: String): String {
        val begin = toml.indexOf(TOML_BEGIN)
        val end = toml.indexOf(TOML_END)
        return if (begin < 0 || end < begin) toml else toml.substring(0, begin) + toml.substring(end + TOML_END.length).trimStart('\n')
    }
}

private const val LAUNCHER = "~/.entangler/bin/entangle"
private const val TOML_BEGIN = "# >>> entangler"
private const val TOML_END = "# <<< entangler"
