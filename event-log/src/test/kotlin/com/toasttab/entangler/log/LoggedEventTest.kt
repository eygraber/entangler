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

package com.toasttab.entangler.log

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private const val STOP =
    """{"at":5,"session":"s","harness":"claude","event":"Stop","tool":null,"micros":7,"pending":0,"withheld":0,"later":0,"blocked":true,""" +
        """"unresolved":1,"resolved":0,"unanalyzed":0,"listed":["subagent:running:a"],"analyses":[{"file":"A.kt","analyzer":"detekt",""" +
        """"outcome":"OK","micros":3,"cached":false,"findings":1,"note":null}],"told":[{"file":"A.kt","analyzer":"detekt","rule":"R","line":2}]}"""
private const val SHELL =
    """{"at":5,"session":"s","harness":"claude","event":"PreToolUse","agent":"a","tool":"Bash","micros":7,"pending":0,"withheld":0,""" +
        """"later":0,"blocked":false,"tasks":{"asked":"detekt","verdict":"nothing found","about":"detekt","files":1,"findings":0},""" +
        """"analyses":[],"told":[]}"""

class LoggedEventTest {
    @Test
    fun `an event is written as the line it was read from`() {
        assertThat(LoggedEvent.read(STOP)!!.line()).isEqualTo(STOP)
        assertThat(LoggedEvent.read(SHELL)!!.line()).isEqualTo(SHELL)
    }

    @Test
    fun `what a line leaves out is read as nothing, and what it adds is passed over`() {
        val bare = LoggedEvent.read("""{"session":"s","event":"Stop","since":"later"}""")!!

        assertThat(bare.session).isEqualTo("s")
        assertThat(bare.tool).isNull()
        assertThat(bare.unresolved).isNull()
        assertThat(bare.analyses).isEmpty()
    }

    @Test
    fun `a finding the agent was told reads with nothing for what its line leaves out`() {
        val read = LoggedEvent.read("""{"session":"s","event":"Stop","told":[{"file":"A.kt","line":3},{}]}""")!!

        assertThat(read.told).containsExactly(ToldFinding(file = "A.kt", line = 3), ToldFinding()).inOrder()
    }

    @Test
    fun `a line that is not an event, or has a field of the wrong type, is none`() {
        assertThat(LoggedEvent.read("not json")).isNull()
        assertThat(LoggedEvent.read("""[1]""")).isNull()
        assertThat(LoggedEvent.read("""{"session":"s","micros":"fast"}""")).isNull()
    }
}
