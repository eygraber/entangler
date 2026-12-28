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

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.nio.file.Path

private const val LAUNCHER = "/opt/entangler (1)/bin/entangle"

private fun reply(json: String): Reply =
    replyOf(Json.parseToJsonElement(json).jsonObject)

private const val DENIED = """{"hookSpecificOutput": {"permissionDecision": "deny"}}"""
private const val CHANGED = """{"hookSpecificOutput": {"updatedInput": {"command": "true"}, "additionalContext": "Changed."}}"""

private class Asked(
    private vararg val replies: String
) {
    val requests = mutableListOf<String>()
    val session = HookSession(::ask, "session-1", Path.of("/repositories/todo"))

    private fun ask(request: String): String {
        requests += request
        return replies[requests.size - 1]
    }
}

class HooksTest {
    @Test
    fun `a hook event is sent as a Claude Code hook with the session's id and directory`() {
        val asked = Asked("")

        asked.session.hook("SessionStart")

        assertThat(asked.requests.single().lines().first()).isEqualTo("HOOK claude")
        assertThat(asked.requests.single().substringAfter("\n"))
            .isEqualTo("""{"hook_event_name":"SessionStart","session_id":"session-1","cwd":"/repositories/todo"}""")
    }

    @Test
    fun `a hook event for a shell command names the shell tool and the command`() {
        val asked = Asked("")

        asked.session.hook("PreToolUse", "cd /work && ./gradlew \"detekt\"\n")

        val event = Json.parseToJsonElement(asked.requests.single().substringAfter("\n")).jsonObject
        assertThat(event.text("hook_event_name")).isEqualTo("PreToolUse")
        assertThat(event.text("tool_name")).isEqualTo("Bash")
        assertThat(event.child("tool_input")).hasSize(1)
        assertThat(event.child("tool_input").text("command")).isEqualTo("cd /work && ./gradlew \"detekt\"\n")
    }

    @Test
    fun `a hook's reply is read as the worker gave it, and no reply at all does nothing`() {
        val asked = Asked("", """{"decision": "block", "reason": "Findings remain."}""")

        assertThat(asked.session.hook("Stop")).isEqualTo(Reply(Effect.NOTHING, "", emptyList()))
        assertThat(asked.session.hook("Stop")).isEqualTo(Reply(Effect.BLOCKED, "Findings remain.", emptyList()))
    }

    @Test
    fun `a session keeps the keys by which each of its replies intervened, in order`() {
        val asked = Asked("{}", DENIED, "{}", CHANGED)

        assertThat(asked.session.intervened).isEmpty()
        repeat(4) {
            asked.session.hook("PreToolUse", "true")
        }

        assertThat(asked.session.intervened).containsExactly("permissionDecision", "updatedInput").inOrder()
    }

    @Test
    fun `an empty reply does nothing`() {
        assertThat(reply("{}")).isEqualTo(Reply(Effect.NOTHING, "", emptyList()))
    }

    @Test
    fun `a reply with context tells the agent that context`() {
        val reply = reply("""{"hookSpecificOutput": {"hookEventName": "PreToolUse", "additionalContext": "Fix them now."}}""")

        assertThat(reply).isEqualTo(Reply(Effect.TOLD, "Fix them now.", emptyList()))
    }

    @Test
    fun `a reply with empty context does nothing`() {
        assertThat(reply("""{"hookSpecificOutput": {"additionalContext": ""}}""").effect).isEqualTo(Effect.NOTHING)
    }

    @Test
    fun `a reply that blocks gives its reason, whatever context it has`() {
        val reply = reply("""{"decision": "block", "reason": "Findings remain.", "hookSpecificOutput": {"additionalContext": "More."}}""")

        assertThat(reply).isEqualTo(Reply(Effect.BLOCKED, "Findings remain.", emptyList()))
        assertThat(reply("""{"decision": "block"}""")).isEqualTo(Reply(Effect.BLOCKED, "", emptyList()))
    }

    @Test
    fun `context given to a turn or a subagent that wants to end holds it`() {
        val stop = reply("""{"hookSpecificOutput": {"hookEventName": "Stop", "additionalContext": "Findings remain."}}""")
        val subagent = reply("""{"hookSpecificOutput": {"hookEventName": "SubagentStop", "additionalContext": "Findings remain."}}""")
        val prompt = reply("""{"hookSpecificOutput": {"hookEventName": "UserPromptSubmit", "additionalContext": "Findings remain."}}""")

        assertThat(stop).isEqualTo(Reply(Effect.BLOCKED, "Findings remain.", emptyList()))
        assertThat(subagent.effect).isEqualTo(Effect.BLOCKED)
        assertThat(prompt.effect).isEqualTo(Effect.TOLD)
    }

    @Test
    fun `a decision other than to block does not block`() {
        assertThat(reply("""{"decision": "approve", "reason": "Fine."}""").effect).isEqualTo(Effect.NOTHING)
    }

    @Test
    fun `a reply that decides on a command or changes its input intervened, by those keys`() {
        val specific = """{"permissionDecision": "deny", "updatedInput": {"command": "true"}, "additionalContext": "No."}"""

        assertThat(
            reply("""{"hookSpecificOutput": $specific}""")
        )
            .isEqualTo(Reply(Effect.TOLD, "No.", listOf("permissionDecision", "updatedInput")))
        assertThat(reply("""{"hookSpecificOutput": {"updatedInput": null}}""").intervened).containsExactly("updatedInput")
        assertThat(reply("""{"permissionDecision": "deny"}""").intervened).isEmpty()
    }

    @Test
    fun `the launcher commands a text names are in the order it names them`() {
        val text = "To check: $LAUNCHER check <file>\nTo format: $LAUNCHER format <file>, or $LAUNCHER mode off. Not /bin/entangle sync."

        assertThat(named(text, LAUNCHER)).containsExactly("check", "format", "mode").inOrder()
    }

    @Test
    fun `a text that names another launcher names no commands`() {
        assertThat(named("To check: /opt/entangler/bin/entangle check <file>", LAUNCHER)).isEmpty()
        assertThat(named("To check: /opt/entangler x1y/bin/entangle check <file>", LAUNCHER)).isEmpty()
    }
}
