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

package com.toasttab.entangler.rules

import com.google.common.truth.Truth.assertThat
import dev.detekt.api.Config
import dev.detekt.test.lint
import org.junit.jupiter.api.Test

private fun messages(code: String): List<String> =
    NoCamelCaseTestName(Config.empty).lint(code, compile = false).map { it.message }

class NoCamelCaseTestNameTest {
    @Test
    fun `a test named in camel case is reported`() {
        val code =
            """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.params.ParameterizedTest

            class TimerTest {
                @Test
                fun missingClassesReportTheCompileTask() = Unit

                @ParameterizedTest
                fun everyVariant(name: String) = Unit
            }
            """.trimIndent()

        assertThat(messages(code))
            .containsExactly(
                "Name the test missingClassesReportTheCompileTask as a sentence in backticks.",
                "Name the test everyVariant as a sentence in backticks."
            )
            .inOrder()
    }

    @Test
    fun `a test named with one word in backticks is reported`() {
        val code =
            """
            import org.junit.jupiter.api.Test

            class TimerTest {
                @Test
                fun `missing`() = Unit
            }
            """.trimIndent()

        assertThat(messages(code)).containsExactly("Name the test `missing` as a sentence in backticks.")
    }

    @Test
    fun `a test of a class declared in a function is reported`() {
        val code =
            """
            import org.junit.jupiter.api.Test

            fun suite() {
                class TimerTest {
                    @Test
                    fun missingClasses() = Unit
                }
            }
            """.trimIndent()

        assertThat(messages(code)).containsExactly("Name the test missingClasses as a sentence in backticks.")
    }

    @Test
    fun `a test named with a sentence and a function that is not a test are not reported`() {
        val code =
            """
            import org.junit.jupiter.api.Test

            class TimerTest {
                @Test
                fun `missing classes report the compile task`() = Unit

                private fun fixture() = Unit
            }
            """.trimIndent()

        assertThat(messages(code)).isEmpty()
    }
}
