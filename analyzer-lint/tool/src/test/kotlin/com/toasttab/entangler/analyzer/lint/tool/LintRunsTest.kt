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

package com.toasttab.entangler.analyzer.lint.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.lint.tool.resolved.ResolvingChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

private val NAMING =
    """
    val probedNames =
        listOf(
            "planted/Backported",
            "planted/Later",
        )
    """.trimIndent() + "\n"

private val ANNOTATED =
    """
    @Deprecated("probed")
    class ProbedLeaf
    """.trimIndent() + "\n"

class LintRunsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `a check is told what the build desugars from the files that list it, which are read again only when they are other files`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")
        val first = root.resolve("first.txt").also { it.writeText("planted/Backported\n") }
        val second = root.resolve("second.txt").also { it.writeText("planted/Later\n") }

        val told =
            withLint { half ->
                val none = half.lintMain(root, checks, file, NAMING)
                val listed = half.lintMain(root, checks, file, NAMING, backported = listOf(first))
                first.writeText("planted/Later\n")
                val kept = half.lintMain(root, checks, file, NAMING, backported = listOf(first))
                val other = half.lintMain(root, checks, file, NAMING, backported = listOf(second))
                listOf(none, listed, kept, other).map { told(it, "NamesDesugared") }
            }

        assertThat(told)
            .containsExactly(
                emptyList<String>(),
                listOf("3 planted/Backported is desugared"),
                listOf("3 planted/Backported is desugared"),
                listOf("4 planted/Later is desugared"),
            )
            .inOrder()
    }

    @Test
    fun `a file annotated with what lint is told to skip is read from memory and has no findings`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")

        val (checked, skipped) =
            withLint { half ->
                half.lintMain(root, checks, file, ANNOTATED) to
                    half.lintMain(root, checks, file, ANNOTATED, listOf("--skip-annotated", "kotlin.Deprecated"))
            }

        assertThat(told(checked, "FollowsSupertypes")).containsExactly("2 ProbedLeaf > Object, runs false, defaults false, beside []")
        assertThat(skipped.findings).isEmpty()
        assertThat(skipped.outcome.toString()).isEqualTo("TOLD")
    }

    @Test
    fun `a run whose command line lint refuses is no result`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")

        val refused =
            assertThrows<IllegalStateException> {
                withLint { it.lintMain(root, checks, file, NAMING, listOf("--no-such-option")) }
            }

        assertThat(refused).hasMessageThat().isEqualTo("lint did not analyze the in-memory content")
    }

    @Test
    fun `a file lint asks for that is not the one under analysis is refused, which lint reports as its own failure in that file`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")
        val other = root.resolve("app/src/main/kotlin/Other.kt")

        val reply =
            withLint { half ->
                half.lintMain(root, checks, file, NAMING)
                other.writeText("class Other\n")
                half.lintMain(root, checks, file, NAMING, others = listOf(other))
            }

        val failures = reply.findings.filter { it.rule == "LintError" }
        assertThat(failures.map { it.file }).containsExactly(other.toString())
        assertThat(failures.single().message).contains("lint asked for $other, which is not the file under analysis")
    }
}
