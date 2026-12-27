package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test

private const val LAUNCHER = "/opt/entangler (1)/bin/entangle"

private fun reply(json: String): Reply =
    replyOf(Json.parseToJsonElement(json).jsonObject)

class HooksTest {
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
    fun `a decision other than to block does not block`() {
        assertThat(reply("""{"decision": "approve", "reason": "Fine."}""").effect).isEqualTo(Effect.NOTHING)
    }

    @Test
    fun `a reply that decides on a command or changes its input intervened, by those keys`() {
        val specific = """{"permissionDecision": "deny", "updatedInput": {"command": "true"}, "additionalContext": "No."}"""

        assertThat(
            reply("""{"hookSpecificOutput": $specific}""")
        ).isEqualTo(Reply(Effect.TOLD, "No.", listOf("permissionDecision", "updatedInput")))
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
