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

package com.toasttab.entangler.harness.devin

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.ServiceLoader

private val DEVIN = Devin()

private fun event(tool: String, input: String): Event =
    DEVIN.event(
        Json.parseToJsonElement("""{"hook_event_name":"PreToolUse","cwd":"/repo","tool_name":"$tool","tool_input":$input}""") as JsonObject
    )!!

class DevinTest {
    @Test
    fun `the worker finds it by its module's service entry`() {
        assertThat(ServiceLoader.load(Harness::class.java).map { it.name }).containsExactly("devin")
    }

    @Test
    fun `it tells of every tool call`() {
        assertThat(DEVIN.setup.tellsEveryCall).isTrue()
    }

    @Test
    fun `a held stop blocks the turn with a reason`() {
        val stop = DEVIN.event(Json.parseToJsonElement("""{"hook_event_name":"Stop","session_id":"s"}""") as JsonObject)!!

        assertThat(DEVIN.reply(stop, Answer(hold = "r"))).isEqualTo("""{"decision":"block","reason":"r"}""")
    }

    @Test
    fun `exec is the shell tool and uses workdir when present`() {
        val plain = event("exec", """{"command":"./gradlew detekt"}""")
        val directed = event("exec", """{"command":"./gradlew detekt","workdir":"/other/repo"}""")
        val bash = event("Bash", """{"command":"ls"}""")

        assertThat(plain.command).isEqualTo("./gradlew detekt")
        assertThat(plain.cwd).isEqualTo(Path.of("/repo"))
        assertThat(directed.command).isEqualTo("./gradlew detekt")
        assertThat(directed.cwd).isEqualTo(Path.of("/other/repo"))
        assertThat(bash.command).isNull()
    }

    @Test
    fun `an edit names its file and replaces the first match only`() {
        val edit = event("edit", """{"file_path":"a/B.kt","old_string":"x","new_string":"y"}""")

        assertThat(edit.edited).containsExactly(Path.of("/repo/a/B.kt"))
        assertThat(edit.proposed("x x")).isEqualTo("y x")
    }

    @Test
    fun `replace_all replaces every match`() {
        val edit = event("edit", """{"file_path":"/r/B.kt","old_string":"x","new_string":"y","replace_all":true}""")

        assertThat(edit.proposed("x x")).isEqualTo("y y")
    }

    @Test
    fun `an edit whose text is absent, or of a file that is not there, proposes nothing`() {
        val edit = event("edit", """{"file_path":"/r/B.kt","old_string":"z","new_string":"y"}""")

        assertThat(edit.proposed("x x")).isNull()
        assertThat(edit.proposed(null)).isNull()
    }

    @Test
    fun `a write proposes its content for a file that does not exist yet`() {
        val write = event("write", """{"file_path":"/r/B.kt","content":"new"}""")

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
        val read = event("read", """{"file_path":"a/B.kt"}""")

        assertThat(read.read).isEqualTo(Path.of("/repo/a/B.kt"))
        assertThat(read.edited).isEmpty()
    }

    @Test
    fun `another tool reads and writes no file the worker follows`() {
        val search = event("grep", """{"pattern":"x","path":"a/B.kt"}""")

        assertThat(search.read).isNull()
        assertThat(search.edited).isEmpty()
        assertThat(search.proposed("x")).isNull()
    }
}
