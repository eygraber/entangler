package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.HookEvent
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.nio.file.Path

private fun event(harness: String, payload: String): HookEvent =
    HookEvent.parse(harness, parseObject(payload)!!)

class HookEventTest {
    @Test
    fun `a shell tool call carries its command and other tool calls carry none`() {
        val shell = event("codex", """{"event":"PostToolUse","tool_name":"Bash","tool_input":{"command":"cd /repo && ls"}}""")
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"x","new_string":"y"}}"""
            )

        assertThat(shell.command).isEqualTo("cd /repo && ls")
        assertThat(edit.command).isNull()
    }

    @Test
    fun `an edit replaces the first match only`() {
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","session_id":"s","cwd":"/repo","tool_name":"Edit","tool_input":{"file_path":"a/B.kt","old_string":"x","new_string":"y"}}"""
            )

        assertThat(edit.editedFiles()).containsExactly(Path.of("/repo/a/B.kt"))
        assertThat(edit.proposedContent("x x")).isEqualTo("y x")
    }

    @Test
    fun `replace_all replaces every match`() {
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"x","new_string":"y","replace_all":true}}"""
            )

        assertThat(edit.proposedContent("x x")).isEqualTo("y y")
    }

    @Test
    fun `an edit whose text is absent proposes nothing`() {
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"z","new_string":"y"}}"""
            )

        assertThat(edit.proposedContent("x x")).isNull()
    }

    @Test
    fun `a write proposes its content for a file that does not exist yet`() {
        val write =
            event("claude", """{"hook_event_name":"PreToolUse","tool_name":"Write","tool_input":{"file_path":"/r/B.kt","content":"new"}}""")

        assertThat(write.proposedContent(null)).isEqualTo("new")
    }

    @Test
    fun `multi edits apply in order`() {
        val edits = """[{"old_string":"a","new_string":"b"},{"old_string":"b","new_string":"c"}]"""
        val multi =
            event("claude", """{"hook_event_name":"PreToolUse","tool_name":"MultiEdit","tool_input":{"file_path":"/r/B.kt","edits":$edits}}""")

        assertThat(multi.proposedContent("a")).isEqualTo("c")
    }

    @Test
    fun `a codex patch names the files it updates and adds`() {
        val patch =
            "*** Begin Patch\\n*** Update File: /repo/a/B.kt\\n@@\\n-x\\n+y\\n" +
                "*** Add File: c/D.kt\\n+z\\n*** Delete File: e/F.kt\\n*** End Patch"
        val codex =
            event(
                "codex",
                """{"event":"PostToolUse","session_id":"s","cwd":"/repo","tool_name":"apply_patch","tool_input":{"command":"$patch"}}"""
            )

        assertThat(codex.name).isEqualTo("PostToolUse")
        assertThat(codex.editedFiles()).containsExactly(Path.of("/repo/a/B.kt"), Path.of("/repo/c/D.kt")).inOrder()
    }

    @Test
    fun `one json object is read without waiting for the stream to end`() {
        val stream = ByteArrayInputStream("""  {"a":"}\"{","b":{"c":1}}{"next":true}""".toByteArray())

        assertThat(readJsonObject(stream)).isEqualTo("""{"a":"}\"{","b":{"c":1}}""")
        assertThat(readJsonObject(stream)).isEqualTo("""{"next":true}""")
        assertThat(readJsonObject(stream)).isNull()
    }
}
