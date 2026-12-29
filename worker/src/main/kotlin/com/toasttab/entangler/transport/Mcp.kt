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

package com.toasttab.entangler.transport

import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** A JSON-RPC message an MCP client sends. One with no [id] expects no answer. */
@Serializable
internal class McpRequest(
    val id: JsonElement? = null,
    val method: String? = null,
    val params: McpParams? = null
) {
    companion object {
        /** The request [text] holds. One whose parameters are of no shape this knows keeps its id and names no method. */
        fun read(text: String): McpRequest? =
            try {
                MCP.decodeFromString<McpRequest>(text)
            } catch (_: SerializationException) {
                try {
                    McpRequest(MCP.decodeFromString<Identified>(text).id)
                } catch (_: SerializationException) {
                    null
                }
            }
    }
}

/** What a request carries: the protocol version of an `initialize`, or the arguments of a `tools/call`. */
@Serializable
internal class McpParams @SkippedByGeneratedSerializer constructor() {
    val protocolVersion: String? = null
    val arguments: JsonElement? = null
}

@Serializable
private class Identified @SkippedByGeneratedSerializer constructor() {
    val id: JsonElement? = null
}

/** The answer to the request [id] names: a [result], or else an [error]. */
@Serializable
internal class McpResponse(
    val jsonrpc: String,
    val id: JsonElement,
    val result: JsonElement? = null,
    val error: McpError? = null,
) {
    /** The response as its line on the connection, without the line's end. */
    fun line(): String =
        MCP.encodeToString(this)

    companion object {
        /** The answer to [id]: [result], or that the method is not one this server has when there is none. */
        fun to(id: JsonElement, result: JsonElement?): McpResponse =
            McpResponse("2.0", id, result, McpError(METHOD_NOT_FOUND, "method not found").takeIf { result == null })
    }
}

@Serializable
internal class McpError(
    val code: Int,
    val message: String
)

/** The result of `initialize`. */
@Serializable
internal class McpInitialized(
    val protocolVersion: String,
    val capabilities: McpCapabilities,
    val serverInfo: McpServer,
)

@Serializable
internal class McpCapabilities(
    val tools: Map<String, String>
)

@Serializable
internal class McpServer(
    val name: String,
    val version: String
)

/** The result of `tools/list`. */
@Serializable
internal class McpTools(
    val tools: List<McpToolListed>
)

@Serializable
internal class McpToolListed(
    val name: String,
    val description: String,
    val inputSchema: McpSchema,
)

@Serializable
internal class McpSchema(
    val type: String,
    val additionalProperties: Boolean
)

/** The result of `tools/call`: text for the caller. */
@Serializable
internal class McpCalled(
    val content: List<McpContent>,
    val isError: Boolean
)

@Serializable
internal class McpContent(
    val type: String,
    val text: String
)

/** [result] as the `result` of a response. */
internal inline fun <reified T> mcpResult(result: T): JsonElement =
    MCP.encodeToJsonElement(result)

internal val MCP =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }
private const val METHOD_NOT_FOUND = -32601
