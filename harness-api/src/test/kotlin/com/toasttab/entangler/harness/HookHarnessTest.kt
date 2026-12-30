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

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import java.nio.file.Path

private const val STOP = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val ADVICE = """{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"a"}"""

/** A harness whose one tool, `Put`, writes the file its `to` names, and whose hook after a tool call names [tools] or none. */
private class Plain(
    tools: String?,
    override val holdsWithContext: Boolean = false
) : HookHarness() {
    override val name = "plain"
    override val title = "Plain"
    override val setup = Setup("", "", false, listOf(Hook(Moment.AFTER_TOOL, tools, Http(1))), null, "")

    override fun call(tool: String, input: JsonObject): ToolCall =
        when (tool) {
            "Bash" -> shell(input)
            "Put" -> ToolCall.Change(listOfNotNull(decode(Put.serializer(), input)?.to))
            else -> ToolCall.Other
        }
}

@Serializable
private class Put(
    val to: String? = null
)

private val PLAIN = Plain(null)

/** A harness whose `Read`, `Write`, `Edit` and `MultiEdit` tools take what Claude Code's tools of those names do. */
private object Filing : HookHarness() {
    override val name = "filing"
    override val title = "Filing"
    override val setup = Setup("", "", false, emptyList(), null, "")

    override fun call(tool: String, input: JsonObject): ToolCall =
        when (tool) {
            "Read" -> read(input)
            "Write" -> write(input)
            "Edit" -> edit(input)
            "MultiEdit" -> multiEdit(input)
            else -> ToolCall.Other
        }
}

/** The event before the call of [tool] with [input] in a session of the [Filing] harness in `/repo`. */
private fun filing(tool: String, input: String): Event =
    Filing.event(HookPayload.read("""{"event":"PreToolUse","cwd":"/repo","tool_name":"$tool","tool_input":$input}""")!!)!!

private fun event(payload: String): Event =
    PLAIN.event(HookPayload.read(payload)!!)!!

class HookHarnessTest {
    @Test
    fun `an event is of the moment its payload names, under either key`() {
        assertThat(event("""{"hook_event_name":"PreToolUse"}""").moment).isEqualTo(Moment.BEFORE_TOOL)
        assertThat(event("""{"event":"UserPromptSubmit"}""").moment).isEqualTo(Moment.PROMPT)
    }

    @Test
    fun `a payload that names no moment the worker acts on is no event`() {
        assertThat(PLAIN.event(HookPayload.read("""{"hook_event_name":"Notification","session_id":"s"}""")!!)).isNull()
        assertThat(PLAIN.event(HookPayload())).isNull()
    }

    @Test
    fun `an event carries its session, and one that names none is of an unknown one`() {
        assertThat(event(STOP).session).isEqualTo("s")
        assertThat(event("""{"event":"Stop"}""").session).isEqualTo("unknown")
    }

    @Test
    fun `only the shell tool's command is a shell command`() {
        val shell = event("""{"event":"PostToolUse","tool_name":"Bash","tool_input":{"command":"cd /repo && ls"}}""")
        val other = event("""{"event":"PostToolUse","tool_name":"Put","tool_input":{"command":"not a shell's","to":"/r/B.kt"}}""")

        assertThat(shell.command).isEqualTo("cd /repo && ls")
        assertThat(other.command).isNull()
    }

    @Test
    fun `a file a tool call writes is named from the session's directory`() {
        val relative = event("""{"event":"PreToolUse","cwd":"/repo","tool_name":"Put","tool_input":{"to":"a/../a/B.kt"}}""")
        val absolute = event("""{"event":"PreToolUse","cwd":"/repo","tool_name":"Put","tool_input":{"to":"/else/C.kt"}}""")

        assertThat(relative.edited).containsExactly(Path.of("/repo/a/B.kt"))
        assertThat(absolute.edited).containsExactly(Path.of("/else/C.kt"))
        assertThat(relative.read).isNull()
        assertThat(relative.proposed("x")).isNull()
    }

    @Test
    fun `a file tool's call says which file it writes and what the file would hold after it`() {
        val written = filing("Write", """{"file_path":"A.kt","content":"class A"}""")
        val edited = filing("Edit", """{"file_path":"A.kt","old_string":"a","new_string":"b","replace_all":true}""")
        val twice =
            filing("MultiEdit", """{"file_path":"A.kt","edits":[{"old_string":"a","new_string":"b"},{"old_string":"b a","new_string":"c"}]}""")

        assertThat(listOf(written, edited, twice).map { it.edited }.distinct()).containsExactly(listOf(Path.of("/repo/A.kt")))
        assertThat(written.proposed("class B")).isEqualTo("class A")
        assertThat(edited.proposed("a a")).isEqualTo("b b")
        assertThat(twice.proposed("a a")).isEqualTo("c")
        assertThat(edited.proposed(null)).isNull()
    }

    @Test
    fun `a file tool's call that leaves out what it writes still says which file changes, and proposes no content`() {
        val written = filing("Write", """{"file_path":"A.kt"}""")
        val edited = filing("Edit", """{"file_path":"A.kt","old_string":"a"}""")
        val partly = filing("MultiEdit", """{"file_path":"A.kt","edits":[{"old_string":"a","new_string":"b"},{"old_string":"c"}]}""")

        assertThat(listOf(written, edited, partly).map { it.edited }.distinct()).containsExactly(listOf(Path.of("/repo/A.kt")))
        assertThat(listOf(written, edited, partly).map { it.proposed("a c") }.distinct()).containsExactly(null)
    }

    @Test
    fun `a file tool's call that names no file writes and reads nothing`() {
        val calls = listOf("Write", "Edit", "MultiEdit", "Read").map { filing(it, """{"content":"class A"}""") }

        assertThat(calls.flatMap { it.edited }).isEmpty()
        assertThat(calls.mapNotNull { it.read }).isEmpty()
        assertThat(filing("Read", """{"file_path":"A.kt"}""").read).isEqualTo(Path.of("/repo/A.kt"))
    }

    @Test
    fun `a stop says whether its turn was already held`() {
        assertThat(event(STOP).held).isFalse()
        assertThat(event("""{"event":"Stop","stop_hook_active":true}""").held).isTrue()
    }

    @Test
    fun `a hook prints what holds the turn, or advice under the event's name, or nothing`() {
        val stop = event(STOP)

        assertThat(PLAIN.reply(stop, Answer(advice = "a", hold = "r"))).isEqualTo("""{"decision":"block","reason":"r"}""")
        assertThat(PLAIN.reply(stop, Answer(advice = "a"))).isEqualTo("$ADVICE}")
        assertThat(PLAIN.reply(stop, Answer())).isEqualTo(NOTHING)
    }

    @Test
    fun `a harness that holds a turn with context prints what holds it as advice, without a decision`() {
        val quiet = Plain(null, holdsWithContext = true)
        val ending = quiet.event(HookPayload.read("""{"hook_event_name":"SubagentStop","agent_id":"a"}""")!!)!!

        assertThat(quiet.reply(event(STOP), Answer(advice = "a", hold = "r")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"r"}}""")
        assertThat(quiet.reply(ending, Answer(hold = "r")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"SubagentStop","additionalContext":"r"}}""")
        assertThat(quiet.reply(event(STOP), Answer(advice = "a"))).isEqualTo("$ADVICE}")
        assertThat(quiet.reply(event(STOP), Answer())).isEqualTo(NOTHING)
    }

    @Test
    fun `an event names the subagent whose tool call or end it is, and the session's own names none`() {
        val call = event("""{"event":"PostToolUse","session_id":"s","agent_id":"a","agent_type":"general-purpose","tool_name":"Put"}""")
        val ending = event("""{"hook_event_name":"SubagentStop","session_id":"s","agent_id":"a","stop_hook_active":true}""")

        assertThat(call.agent).isEqualTo("a")
        assertThat(call.session).isEqualTo("s")
        assertThat(ending.moment).isEqualTo(Moment.SUBAGENT_STOP)
        assertThat(ending.agent).isEqualTo("a")
        assertThat(ending.held).isTrue()
        assertThat(event(STOP).agent).isNull()
    }

    @Test
    fun `a payload reads the background tasks a harness lists, each with as much as the harness says of it`() {
        val tasks = """[{"id":"a","type":"subagent","status":"running","started":3},{"id":"b","type":"shell"},{}]"""

        val read = HookPayload.read("""{"event":"Stop","background_tasks":$tasks}""")

        assertThat(read?.backgroundTasks)
            .containsExactly(BackgroundTask("a", "subagent", "running"), BackgroundTask(id = "b", type = "shell"), BackgroundTask())
            .inOrder()
    }

    @Test
    fun `a stop says which subagents still run in the background, when the harness lists its background tasks`() {
        val tasks =
            """[{"id":"a","type":"subagent","status":"running"},{"id":"b","type":"subagent","status":"completed"},
                {"id":"c","type":"shell","status":"running"},{"id":"d","type":"subagent"}]"""

        assertThat(event("""{"event":"Stop","background_tasks":$tasks}""").running).containsExactly("a", "d")
        assertThat(event("""{"event":"Stop","background_tasks":$tasks}""").listed)
            .containsExactly("subagent:running:a", "subagent:completed:b", "shell:running:c", "subagent:null:d")
            .inOrder()
        assertThat(event("""{"event":"Stop","background_tasks":[]}""").running).isEmpty()
        assertThat(event(STOP).running).isNull()
    }

    @Test
    fun `a notice for the person is added to what the hook prints`() {
        val stop = event(STOP)

        assertThat(PLAIN.reply(stop, Answer(notice = "n"))).isEqualTo("""{"systemMessage":"n"}""")
        assertThat(PLAIN.reply(stop, Answer(advice = "a", notice = "n"))).isEqualTo("""$ADVICE,"systemMessage":"n"}""")
    }

    @Test
    fun `a harness tells of every tool call when its hook after one names no tools`() {
        assertThat(Plain(null).setup.tellsEveryCall).isTrue()
        assertThat(Plain("Put").setup.tellsEveryCall).isFalse()
        assertThat(Setup("", "", false, listOf(Hook(Moment.BEFORE_TOOL, null, Http(1))), null, "").tellsEveryCall).isFalse()
        assertThat(Setup("", "", false, emptyList(), null, "").tellsEveryCall).isFalse()
    }

    @Test
    fun `an agent reads what a hook prints before a tool call unless its harness says otherwise`() {
        assertThat(Plain(null).hearsBeforeTools).isTrue()
    }

    @Test
    fun `an event carries no mark unless its harness gives one`() {
        assertThat(event(STOP).mark).isNull()
    }

    @Test
    fun `a call that writes no file it can show proposes no content`() {
        val shell = event("""{"event":"PreToolUse","tool_name":"Bash","tool_input":{"command":"ls"}}""")
        val changed = event("""{"event":"PreToolUse","tool_name":"Put","tool_input":{"to":"/r/B.kt"}}""")
        val unknown = event("""{"event":"PreToolUse","tool_name":"Search","tool_input":{}}""")
        val read = filing("Read", """{"file_path":"A.kt"}""")

        assertThat(listOf(shell, changed, unknown, read).map { it.proposed("class A") }).containsExactly(null, null, null, null)
    }

    @Test
    fun `a payload keeps the object it was read from and prints what it was given`() {
        val text = """{"hook_event_name":"Stop","session_id":"s","stop_hook_active":true}"""
        val payload = HookPayload.read("""{"hook_event_name":"Stop","session_id":"s","stop_hook_active":true,"turn":7}""")!!

        assertThat(payload.raw!!.keys).containsExactly("hook_event_name", "session_id", "stop_hook_active", "turn")
        assertThat(payload.print()).isEqualTo(text)
    }

    @Test
    fun `a harness can name its own shell tool and override the working directory from its input`() {
        val custom =
            object : HookHarness() {
                override val name = "custom"
                override val title = "Custom"
                override val setup = Setup("", "", false, emptyList(), null, "")

                override fun call(tool: String, input: JsonObject): ToolCall =
                    decode(Exec.serializer(), input)?.takeIf { tool == "exec" }?.let { ToolCall.Shell(it.command, it.workdir) } ?: ToolCall.Other
            }
        val payload =
            HookPayload.read("""{"event":"PreToolUse","cwd":"/session","tool_name":"exec","tool_input":{"command":"ls","workdir":"/other"}}""")!!

        val event = custom.event(payload)!!

        assertThat(event.command).isEqualTo("ls")
        assertThat(event.cwd).isEqualTo(Path.of("/other"))
    }

    @Test
    fun `a payload with a field of the wrong type is no payload, and a tool input of the wrong shape is a call that changes nothing`() {
        val odd = event("""{"event":"PreToolUse","cwd":"/repo","tool_name":"Put","tool_input":{"to":["a"]}}""")
        val bare = event("""{"event":"PreToolUse","cwd":"/repo","tool_name":"Put","tool_input":"text"}""")

        assertThat(HookPayload.read("""{"event":"Stop","session_id":{"id":"s"}}""")).isNull()
        assertThat(HookPayload.read("""{"event":"Stop","background_tasks":"none"}""")).isNull()
        assertThat(HookPayload.read("not json")).isNull()
        assertThat(odd.edited).isEmpty()
        assertThat(bare.edited).isEmpty()
        assertThat(bare.tool).isEqualTo("Put")
    }

    @Test
    fun `a null where a value is expected reads as the value's default`() {
        val stop = event("""{"event":"Stop","stop_hook_active":null,"agent_id":null,"background_tasks":null}""")

        assertThat(stop.held).isFalse()
        assertThat(stop.agent).isNull()
        assertThat(stop.running).isNull()
    }
}

@Serializable
private class Exec(
    val command: String? = null,
    val workdir: String? = null
)
