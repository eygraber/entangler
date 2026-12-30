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

package com.toasttab.entangler.harness.claude

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Moment
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.ServiceLoader

private val CLAUDE = ClaudeCode()

private fun event(tool: String, input: String): Event =
    CLAUDE.event(
        HookPayload.read("""{"hook_event_name":"PreToolUse","cwd":"/repo","tool_name":"$tool","tool_input":$input}""")!!
    )!!

class ClaudeCodeTest {
    @Test
    fun `the worker finds it by its module's service entry`() {
        assertThat(ServiceLoader.load(Harness::class.java).map { it.name }).containsExactly("claude")
    }

    @Test
    fun `it tells of every tool call`() {
        assertThat(CLAUDE.setup.tellsEveryCall).isTrue()
    }

    @Test
    fun `what holds a turn or a subagent is context to act on, with no decision for the person to be shown`() {
        val stop = CLAUDE.event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s"}""")!!)!!
        val ending =
            CLAUDE.event(
                HookPayload.read("""{"hook_event_name":"SubagentStop","session_id":"s","agent_id":"a"}""")!!
            )!!

        assertThat(CLAUDE.reply(stop, Answer(hold = "r")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"r"}}""")
        assertThat(CLAUDE.reply(ending, Answer(hold = "r")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"SubagentStop","additionalContext":"r"}}""")
    }

    @Test
    fun `it is told when a subagent ends`() {
        assertThat(CLAUDE.setup.hooks.map { it.moment }).contains(Moment.SUBAGENT_STOP)
    }

    @Test
    fun `an edit names its file and replaces the first match only`() {
        val edit = event("Edit", """{"file_path":"a/B.kt","old_string":"x","new_string":"y"}""")

        assertThat(edit.edited).containsExactly(Path.of("/repo/a/B.kt"))
        assertThat(edit.proposed("x x")).isEqualTo("y x")
    }

    @Test
    fun `replace_all replaces every match`() {
        val edit = event("Edit", """{"file_path":"/r/B.kt","old_string":"x","new_string":"y","replace_all":true}""")

        assertThat(edit.proposed("x x")).isEqualTo("y y")
    }

    @Test
    fun `an edit whose text is absent, or of a file that is not there, proposes nothing`() {
        val edit = event("Edit", """{"file_path":"/r/B.kt","old_string":"z","new_string":"y"}""")

        assertThat(edit.proposed("x x")).isNull()
        assertThat(edit.proposed(null)).isNull()
    }

    @Test
    fun `a write proposes its content for a file that does not exist yet`() {
        val write = event("Write", """{"file_path":"/r/B.kt","content":"new"}""")

        assertThat(write.edited).containsExactly(Path.of("/r/B.kt"))
        assertThat(write.proposed(null)).isEqualTo("new")
    }

    @Test
    fun `multi edits apply in order, and propose nothing when one finds no match`() {
        val multi =
            event("MultiEdit", """{"file_path":"/r/B.kt","edits":[{"old_string":"a","new_string":"b"},{"old_string":"b","new_string":"c"}]}""")

        assertThat(multi.proposed("a")).isEqualTo("c")
        assertThat(multi.proposed("z")).isNull()
    }

    @Test
    fun `a read names its file and writes none`() {
        val read = event("Read", """{"file_path":"a/B.kt"}""")

        assertThat(read.read).isEqualTo(Path.of("/repo/a/B.kt"))
        assertThat(read.edited).isEmpty()
    }

    @Test
    fun `Bash is the shell tool, and its command writes no file the worker knows of ahead`() {
        val shell = event("Bash", """{"command":"./gradlew detekt","file_path":"a/B.kt"}""")

        assertThat(shell.command).isEqualTo("./gradlew detekt")
        assertThat(shell.edited).isEmpty()
        assertThat(shell.read).isNull()
    }

    @Test
    fun `another tool reads and writes no file the worker follows`() {
        val search = event("Grep", """{"pattern":"x","file_path":"a/B.kt"}""")

        assertThat(search.read).isNull()
        assertThat(search.edited).isEmpty()
        assertThat(search.command).isNull()
        assertThat(search.proposed("x")).isNull()
    }
}
