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
import org.junit.jupiter.api.Test

class ChecksTest {
    private val printed = mutableListOf<String>()
    private val checks = Checks(printed::add)

    @Test
    fun `what held is printed as ok, without its detail`() {
        assertThat(checks.expect(true, "the worker answers", "pid 1")).isTrue()

        assertThat(printed).containsExactly("ok    the worker answers")
    }

    @Test
    fun `what did not hold is printed as FAIL, with its detail indented under it`() {
        assertThat(checks.expect(false, "the worker answers", "no reply\nafter 5 s\n\n")).isFalse()

        assertThat(printed).containsExactly("FAIL  the worker answers", "        no reply", "        after 5 s").inOrder()
    }

    @Test
    fun `a detail is cut to twelve lines of two hundred characters`() {
        checks.expect(false, "short", (1..20).joinToString("\n") { "$it" + "x".repeat(300) })

        assertThat(printed).hasSize(13)
        assertThat(printed[1]).isEqualTo("        1" + "x".repeat(199))
        assertThat(printed.last()).startsWith("        12x")
    }

    @Test
    fun `no detail prints one empty line under the failure`() {
        checks.expect(false, "nothing to show")

        assertThat(printed).containsExactly("FAIL  nothing to show", "        ").inOrder()
    }

    @Test
    fun `a detail that is not text is printed as it prints itself`() {
        checks.expect(false, "both report it", listOf(true, false))

        assertThat(printed).containsExactly("FAIL  both report it", "        [true, false]").inOrder()
    }

    @Test
    fun `everything holding finishes with all held and status 0`() {
        checks.expect(true, "one")
        checks.expect(true, "two")

        assertThat(checks.finish()).isEqualTo(0)
        assertThat(printed.last()).isEqualTo("all held")
    }

    @Test
    fun `no checks at all finish with all held and status 0`() {
        assertThat(checks.finish()).isEqualTo(0)
        assertThat(printed).containsExactly("all held")
    }

    @Test
    fun `failures finish with their count and status 1`() {
        checks.expect(false, "one")
        checks.expect(true, "two")
        checks.expect(false, "three")

        assertThat(checks.finish()).isEqualTo(1)
        assertThat(printed.last()).isEqualTo("2 did not hold")
    }

    @Test
    fun `what a command printed says what it checked, with the detail of what did not hold`() {
        checks.expect(true, "the worker answers")
        checks.expect(false, "the file passes", "detekt FINDINGS\n  3:1 MagicNumber")
        checks.print("      findings told: 2")
        checks.expect(true, "the worker stopped")
        checks.finish()

        assertThat(outcomes(printed.joinToString("\n")))
            .containsExactly(
                Outcome("the worker answers", true, ""),
                Outcome("the file passes", false, "detekt FINDINGS\n  3:1 MagicNumber"),
                Outcome("the worker stopped", true, ""),
            )
            .inOrder()
    }
}
