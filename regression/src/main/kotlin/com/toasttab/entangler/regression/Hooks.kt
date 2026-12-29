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

import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.hookEvent
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.file.Path

/** What a hook's reply does to the agent. */
internal enum class Effect { TOLD, NOTHING, BLOCKED }

/** A hook's reply: its [effect], the [text] it tells the agent or blocks with, and the keys by which it [intervened] in a command. */
internal data class Reply(
    val effect: Effect,
    val text: String,
    val intervened: List<String>,
)

/**
 * Reads the reply the worker gave a Claude Code hook, the JSON object [text] holds. Context given to a turn or a subagent that wants to end holds it, as a
 * decision to block does.
 */
@Suppress("NoRawJson")
internal fun replyOf(text: String): Reply {
    val reply = Json.parseToJsonElement(text).jsonObject
    val specific = reply.child("hookSpecificOutput")
    val intervened = INTERVENTIONS.filter { it in specific }
    val context = specific.text("additionalContext").orEmpty()
    return when {
        reply.text("decision") == "block" -> Reply(Effect.BLOCKED, reply.text("reason").orEmpty(), intervened)
        context.isNotEmpty() && specific.text("hookEventName") in ENDINGS -> Reply(Effect.BLOCKED, context, intervened)
        context.isNotEmpty() -> Reply(Effect.TOLD, context, intervened)
        else -> Reply(Effect.NOTHING, context, intervened)
    }
}

/** A Claude Code session with the id [session], started in [directory], whose hook events [ask] sends to the worker. */
internal class HookSession(
    private val ask: (String) -> String,
    private val session: String,
    private val directory: Path,
) {
    private val interventions = mutableListOf<String>()

    /** The keys by which replies so far refused or changed a command. */
    val intervened: List<String> = interventions

    /** Sends the hook event [name], for the shell [command] when one is given, and returns the worker's reply. */
    fun hook(name: String, command: String? = null): Reply {
        val event = hookEvent(session, directory.toString(), name, command)
        val reply = replyOf(ask("HOOK claude\n${event.print()}").ifEmpty { "{}" })
        interventions += reply.intervened
        return reply
    }
}

/** The launcher commands [text] names, in the order it names them. */
internal fun named(text: String, launcher: String): List<String> =
    Regex(Regex.escape(launcher) + " ([a-z-]+)").findAll(text).map { it.groupValues[1] }.toList()

private val ENDINGS = setOf("Stop", "SubagentStop")
private val INTERVENTIONS = listOf("permissionDecision", "updatedInput")
