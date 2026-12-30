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
    NoDefaultOnInjected(Config.empty).lint(code, compile = false).map { it.message }

class NoDefaultOnInjectedTest {
    @Test
    fun `a function a class is constructed with is reported when it has a default`() {
        val code =
            """
            class Timer(private val clock: () -> Long = System::nanoTime, val limit: Long = 5)
            """.trimIndent()

        assertThat(messages(code)).containsExactly("clock of Timer is a function with a default value.")
    }

    @Test
    fun `nullable and suspending functions and those of secondary constructors are reported`() {
        val code =
            """
            class Reader(val read: ((String) -> String)? = null, val wait: suspend () -> Unit = {}) {
                constructor(limit: Int, probe: (Int) -> Boolean = { true }) : this()
            }
            """.trimIndent()

        assertThat(messages(code))
            .containsExactly(
                "read of Reader is a function with a default value.",
                "wait of Reader is a function with a default value.",
                "probe of Reader is a function with a default value."
            )
    }

    @Test
    fun `a class declared in another class is reported`() {
        val code =
            """
            class Timers {
                class Timer(private val clock: () -> Long = System::nanoTime)
            }
            """.trimIndent()

        assertThat(messages(code)).containsExactly("clock of Timer is a function with a default value.")
    }

    @Test
    fun `a function without a default is not reported`() {
        val code =
            """
            class Timer(private val clock: () -> Long, val limit: Long = 5)
            """.trimIndent()

        assertThat(messages(code)).isEmpty()
    }

    @Test
    fun `a default on a function's own parameter is not reported`() {
        val code =
            """
            class Timer {
                fun measure(clock: () -> Long = System::nanoTime): Long = clock()
            }

            fun measure(clock: () -> Long = System::nanoTime): Long = clock()
            """.trimIndent()

        assertThat(messages(code)).isEmpty()
    }
}
