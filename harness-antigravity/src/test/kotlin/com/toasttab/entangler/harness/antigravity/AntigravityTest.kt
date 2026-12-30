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

package com.toasttab.entangler.harness.antigravity

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Moment
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.ServiceLoader

private val AGY = Antigravity()
private const val COMMON = """"conversationId":"c1","rootConversationId":"c1","cwd":"/repo","workspacePaths":["/repo"],"modelName":"m""""

private fun read(fields: String): Event? =
    AGY.event(HookPayload.read("{$COMMON,$fields}")!!)

private fun tool(event: String, name: String, args: String, more: String = ""): Event =
    read(""""hookEventName":"$event","stepIdx":2,"toolCall":{"args":$args,"id":"call_1","name":"$name"}$more""")!!

class AntigravityTest {
    @Test
    fun `the worker finds it by its module's service entry`() {
        assertThat(ServiceLoader.load(Harness::class.java).map { it.name }).containsExactly("agy")
    }

    @Test
    fun `it tells of every tool call, and the agent reads nothing before one`() {
        assertThat(AGY.setup.tellsEveryCall).isTrue()
        assertThat(AGY.hearsBeforeTools).isFalse()
    }

    @Test
    fun `a session start names the conversation and its directory, and what it is told is a message for the model`() {
        val start = read(""""hookEventName":"SessionStart"""")!!

        assertThat(start.moment).isEqualTo(Moment.SESSION_START)
        assertThat(start.session).isEqualTo("c1")
        assertThat(start.agent).isNull()
        assertThat(start.cwd).isEqualTo(Path.of("/repo"))
        assertThat(AGY.reply(start, Answer(advice = "a"))).isEqualTo("""{"injectSteps":[{"systemMessage":{"systemMessage":"a"}}]}""")
        assertThat(AGY.reply(start, Answer())).isEqualTo("{}")
    }

    @Test
    fun `the first model call of a run is the prompt, and a later one is no event`() {
        val first = read(""""hookEventName":"PreInvocation","initialNumSteps":1,"invocationNum":0""")
        val later = read(""""hookEventName":"PreInvocation","initialNumSteps":9,"invocationNum":4""")

        assertThat(first?.moment).isEqualTo(Moment.PROMPT)
        assertThat(AGY.reply(first!!, Answer(advice = "a"))).isEqualTo("""{"injectSteps":[{"systemMessage":{"systemMessage":"a"}}]}""")
        assertThat(later).isNull()
        assertThat(read(""""hookEventName":"PostInvocation","invocationNum":0""")).isNull()
    }

    @Test
    fun `a write names its file and proposes its content, and one that appends proposes nothing`() {
        val whole = tool("PreToolUse", "write_file", """{"Content":"hello","Overwrite":true,"Path":"/repo/notes.txt"}""")
        val added = tool("PreToolUse", "write_file", """{"Content":"more","Append":true,"Path":"notes.txt"}""")

        assertThat(whole.moment).isEqualTo(Moment.BEFORE_TOOL)
        assertThat(whole.tool).isEqualTo("write_file")
        assertThat(whole.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(whole.proposed("old")).isEqualTo("hello")
        assertThat(added.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(added.proposed("old")).isNull()
    }

    @Test
    fun `an edit names its file and replaces the first match of its target`() {
        val edit = tool("PreToolUse", "edit_file", """{"Path":"/repo/notes.txt","Replacement":"goodbye","Target":"hello"}""")
        val unknown = tool("PreToolUse", "edit_file", """{"Path":"/repo/notes.txt"}""")

        assertThat(edit.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(edit.proposed("hello hello")).isEqualTo("goodbye hello")
        assertThat(edit.proposed("other")).isNull()
        assertThat(unknown.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(unknown.proposed("hello")).isNull()
    }

    @Test
    fun `run_command is the shell tool, read_file reads, and another tool does neither`() {
        val shell = tool("PreToolUse", "run_command", """{"CommandLine":"./gradlew detekt","WaitMsBeforeAsync":5000,"toolSummary":"s"}""")
        val read = tool("PostToolUse", "read_file", """{"Path":"a/B.kt"}""", ""","result":"r","error":""""")
        val other = tool("PostToolUse", "search_web", """{"Query":"q"}""")

        assertThat(shell.command).isEqualTo("./gradlew detekt")
        assertThat(shell.cwd).isEqualTo(Path.of("/repo"))
        assertThat(read.read).isEqualTo(Path.of("/repo/a/B.kt"))
        assertThat(read.edited).isEmpty()
        assertThat(other.command).isNull()
        assertThat(other.read).isNull()
        assertThat(other.edited).isEmpty()
        assertThat(listOf(shell, read, other).map { it.proposed("x") }).containsExactly(null, null, null)
    }

    @Test
    fun `a tool call without arguments is of its tool and changes nothing`() {
        val bare = read(""""hookEventName":"PreToolUse","toolCall":{"id":"call_1","name":"write_file"}""")!!

        assertThat(bare.tool).isEqualTo("write_file")
        assertThat(bare.edited).isEmpty()
        assertThat(bare.proposed("x")).isNull()
    }

    @Test
    fun `what is told after a tool call is added to what the tool printed, and nothing told leaves that alone`() {
        val after = tool("PostToolUse", "write_file", """{"Content":"x","Path":"/repo/A.kt"}""", ""","result":"Created file.","error":""""")
        val silent = tool("PostToolUse", "write_file", """{"Content":"x","Path":"/repo/A.kt"}""")

        assertThat(after.moment).isEqualTo(Moment.AFTER_TOOL)
        assertThat(AGY.reply(after, Answer(advice = "a"))).isEqualTo("""{"overwriteResult":"Created file.\n\na"}""")
        assertThat(AGY.reply(after, Answer())).isEqualTo("{}")
        assertThat(AGY.reply(silent, Answer(advice = "a"))).isEqualTo("""{"overwriteResult":"a"}""")
    }

    @Test
    fun `nothing is printed before a tool call`() {
        val before = tool("PreToolUse", "run_command", """{"CommandLine":"ls"}""")

        assertThat(AGY.reply(before, Answer(advice = "a"))).isEqualTo("{}")
    }

    @Test
    fun `a held stop continues the run with the reason, and one already continued says so`() {
        val stop =
            read(
                """"hookEventName":"Stop","continuationActive":false,"executionNum":0,"fullyIdle":true,"terminationReason":"NO_TOOL_CALL""""
            )!!
        val again =
            read(
                """"hookEventName":"Stop","continuationActive":true,"executionNum":1,"fullyIdle":true,"terminationReason":"NO_TOOL_CALL""""
            )!!

        assertThat(stop.moment).isEqualTo(Moment.STOP)
        assertThat(stop.held).isFalse()
        assertThat(again.held).isTrue()
        assertThat(AGY.reply(stop, Answer(hold = "r"))).isEqualTo("""{"decision":"continue","reason":"r"}""")
        assertThat(AGY.reply(stop, Answer())).isEqualTo("""{"decision":"stop"}""")
    }

    @Test
    fun `a run that the person cancelled or that failed is not a stop to hold`() {
        assertThat(read(""""hookEventName":"Stop","terminationReason":"USER_CANCELED"""")).isNull()
        assertThat(read(""""hookEventName":"Stop","terminationReason":"ERROR","error":"e"""")).isNull()
        assertThat(read(""""hookEventName":"Stop"""")?.moment).isEqualTo(Moment.STOP)
    }

    @Test
    fun `a subagent's tool call and end belong to the conversation it was started from`() {
        val nested = """"conversationId":"c2","rootConversationId":"c1","cwd":"/repo""""
        val call =
            AGY.event(
                HookPayload.read(
                    """{$nested,"hookEventName":"PostToolUse","toolCall":{"args":{"Path":"A.kt","Content":"x"},"name":"write_file"}}"""
                )!!
            )!!
        val end = AGY.event(HookPayload.read("""{$nested,"hookEventName":"Stop","terminationReason":"NO_TOOL_CALL"}""")!!)!!

        assertThat(call.session).isEqualTo("c1")
        assertThat(call.agent).isEqualTo("c2")
        assertThat(end.moment).isEqualTo(Moment.SUBAGENT_STOP)
        assertThat(end.agent).isEqualTo("c2")
        assertThat(AGY.event(HookPayload.read("""{$nested,"hookEventName":"SessionStart"}""")!!)).isNull()
        assertThat(AGY.event(HookPayload.read("""{$nested,"hookEventName":"PreInvocation","invocationNum":0}""")!!)).isNull()
    }

    @Test
    fun `a session uses its command directory, or its first workspace without one, and one with neither has none`() {
        val first = AGY.event(HookPayload.read("""{"conversationId":"c","cwd":"","workspacePaths":["/w"],"hookEventName":"SessionStart"}""")!!)!!
        val none = AGY.event(HookPayload.read("""{"hookEventName":"SessionStart"}""")!!)!!
        val both = AGY.event(HookPayload.read("""{"cwd":"/w/sub","workspacePaths":["/w"],"hookEventName":"SessionStart"}""")!!)!!

        assertThat(first.cwd).isEqualTo(Path.of("/w"))
        assertThat(both.cwd).isEqualTo(Path.of("/w/sub"))
        assertThat(none.cwd).isNull()
        assertThat(none.session).isEqualTo("unknown")
    }

    @Test
    fun `a payload of another format, or one with a field of the wrong type, is no event`() {
        assertThat(AGY.event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s"}""")!!)).isNull()
        assertThat(AGY.event(HookPayload.read("""{"hookEventName":"PostToolUse","toolCall":"write_file"}""")!!)).isNull()
        assertThat(AGY.event(HookPayload())).isNull()
    }
}
