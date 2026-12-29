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

package com.toasttab.entangler.harness

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * What a hook sends, in the format Claude Code defined. Every field may be absent, and fields this does not name are ignored.
 *
 * @property hookEventName the event, which [event] names instead in a payload that comes through an MCP tool call
 * @property sessionId the harness's id for the session
 * @property agentId the subagent the event is of, absent for the session's own agent
 * @property cwd the directory the session works in
 * @property toolName the harness's name for the tool a tool call uses
 * @property toolInput what the tool was called with, whose shape depends on the harness and the tool
 * @property stopHookActive whether the turn or subagent that wants to end was already kept from ending once
 * @property backgroundTasks what the harness says still runs in the background, or null when it does not say
 * @property raw the whole object as it was sent, for a harness whose format is its own
 */
@Serializable
data class HookPayload(
    @SerialName("hook_event_name") val hookEventName: String? = null,
    val event: String? = null,
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("agent_id") val agentId: String? = null,
    val cwd: String? = null,
    @SerialName("tool_name") val toolName: String? = null,
    @SerialName("tool_input") val toolInput: JsonElement? = null,
    @SerialName("stop_hook_active") val stopHookActive: Boolean = false,
    @SerialName("background_tasks") val backgroundTasks: List<BackgroundTask>? = null,
    @Transient val raw: JsonObject? = null,
) {
    /** The payload as a harness sends it, with nothing for what it does not say. */
    fun print(): String =
        FORMAT.encodeToString(serializer(), this)

    @Suppress("NoRawJson")
    companion object {
        /** The payload [text] holds, or null when it is not JSON of this shape. */
        fun read(text: String): HookPayload? =
            try {
                read(FORMAT.parseToJsonElement(text))
            } catch (_: SerializationException) {
                null
            }

        /** The payload [element] is, or null when it is not of this shape. */
        fun read(element: JsonElement): HookPayload? =
            try {
                FORMAT.decodeFromJsonElement<HookPayload>(element).copy(raw = element as? JsonObject)
            } catch (_: SerializationException) {
                null
            }
    }
}

/**
 * Something a harness says runs in the background of a session, by its [id] and the [type] the harness gives it. A task
 * with no [status] is taken to be running.
 */
@Serializable
data class BackgroundTask(
    val id: String? = null,
    val type: String? = null,
    val status: String? = null
)

/**
 * What a hook prints, in the format Claude Code defined. One with nothing set prints as an empty object.
 *
 * @property decision `block` to keep a turn from ending, for the [reason] given
 * @property hookSpecificOutput context for the agent to read, or null when there is none
 * @property systemMessage a line for the person at the keyboard
 */
@Serializable
data class HookReply(
    val decision: String? = null,
    val reason: String? = null,
    val hookSpecificOutput: HookOutput? = null,
    val systemMessage: String? = null,
) {
    /** The reply as the hook prints it. */
    fun print(): String =
        FORMAT.encodeToString(this)

    companion object {
        /** The reply [text] holds, or null when it is not JSON of this shape. */
        fun read(text: String): HookReply? =
            try {
                FORMAT.decodeFromString<HookReply>(text)
            } catch (_: SerializationException) {
                null
            }
    }
}

/** Context, [additionalContext], that a hook adds for the agent to read at the event named [hookEventName]. */
@Serializable
data class HookOutput(
    val hookEventName: String,
    val additionalContext: String
)

/** Reads the hook format leniently: fields it does not know are ignored, and a null where a value is required is its default. */
internal val FORMAT =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }
