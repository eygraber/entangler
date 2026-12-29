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
import org.junit.jupiter.api.Test

class HookReplyTest {
    @Test
    fun `a reply reads back from what it prints, and one with nothing set prints as an empty object`() {
        val held = HookReply(decision = "block", reason = "findings", systemMessage = "a newer version is out")
        val advised = HookReply(hookSpecificOutput = HookOutput("PostToolUse", "advice"))

        assertThat(held.print()).isEqualTo("""{"decision":"block","reason":"findings","systemMessage":"a newer version is out"}""")
        assertThat(HookReply.read(held.print())).isEqualTo(held)
        assertThat(HookReply.read(advised.print())).isEqualTo(advised)
        assertThat(HookReply().print()).isEqualTo("{}")
        assertThat(HookReply.read("{}")).isEqualTo(HookReply())
    }

    @Test
    fun `a reply is read leniently, without what it does not know and with nothing for a null`() {
        val read = HookReply.read("""{"decision": "block", "reason": null, "continue": true}""")

        assertThat(read).isEqualTo(HookReply(decision = "block"))
    }

    @Test
    fun `text that is not a reply of this shape reads as none`() {
        assertThat(HookReply.read("not JSON")).isNull()
        assertThat(HookReply.read("""["block"]""")).isNull()
        assertThat(HookReply.read("""{"hookSpecificOutput": "advice"}""")).isNull()
    }
}
