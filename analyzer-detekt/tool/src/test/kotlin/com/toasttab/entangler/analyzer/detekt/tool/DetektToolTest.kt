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

package com.toasttab.entangler.analyzer.detekt.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors

private val directory = Files.createTempDirectory("detekt-tool")
private val jar = directory.resolve("lib.jar").also { write(it, directory.resolve("work"), "Api" to "public class Api {}") }

private fun file(index: Int, baseline: String? = null): ToolRequest<DetektSettings> =
    request("shared", directory, jar, "package app\n\nfun unknown(): Int = missing${index}x()\n", "src/main/kotlin/app/File$index.kt", baseline)

class DetektToolTest {
    @Test
    fun `source with a syntax error or a compiler error gets no rules run, and the reply says where the error is`() {
        DetektTool().use { tool ->
            val clean = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n}\n"))
            val markers = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n}\n<<<<<<< HEAD\n"))
            val unresolved = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n    missing()\n}\n"))

            assertThat(clean.errors).isEmpty()
            assertThat(clean.findings.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(markers.errors.map { it.line }).containsExactly(5)
            assertThat(markers.findings).isEmpty()
            assertThat(unresolved.errors.map { it.line }).containsExactly(4)
            assertThat(unresolved.findings).isEmpty()
        }
    }

    @Test
    fun `a request for the errors alone runs no rules on source that compiles, and says where the errors are in source that does not`() {
        DetektTool().use { tool ->
            val clean = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n}\n", errorsOnly = true))
            val unresolved = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n    missing()\n}\n", errorsOnly = true))

            assertThat(clean.errors).isEmpty()
            assertThat(clean.findings).isEmpty()
            assertThat(unresolved.errors.map { it.line }).containsExactly(4)
        }
    }

    @Test
    fun `a file resolves against the files beside it ahead of the classpath, and only its own errors are reported`() {
        DetektTool().use { tool ->
            val caller = "package app\n\nfun two(): Int = lib.Api.two() + helper()\n"
            val beside =
                listOf(
                    DetektSource("src/main/kotlin/lib/Api.kt", "package lib\n\nobject Api {\n    fun two(): Int = 2\n}\n"),
                    DetektSource("src/main/kotlin/app/Helper.kt", "package app\n\nfun helper(): Int = missing()\n")
                )
            val alone = tool.analyze(request("shared", directory, jar, caller))
            val together = tool.analyze(request("shared", directory, jar, caller, beside = beside))
            val after = tool.analyze(request("shared", directory, jar, caller))

            assertThat(alone.errors).isNotEmpty()
            assertThat(together.errors).isEmpty()
            assertThat(after.errors).hasSize(alone.errors.size)
        }
    }

    @Test
    fun `a file that compiles against the classpath and not beside the files it was given is answered from the classpath`() {
        DetektTool().use { tool ->
            val caller = "package app\n\nfun f() {\n}\n\nfun one(): Any = lib.Api()\n"
            val beside = listOf(DetektSource("src/main/kotlin/lib/Api.kt", "package lib\n\nclass Api private constructor()\n"))

            val reply = tool.analyze(request("shared", directory, jar, caller, beside = beside))

            assertThat(reply.errors).isEmpty()
            assertThat(reply.findings.map { it.rule }).contains("EmptyFunctionBlock")
        }
    }

    @Test
    fun `requests at once for one setup with type resolution each get the answer for their own file`() {
        val tool = DetektTool()
        val threads = Executors.newFixedThreadPool(8)
        try {
            val replies = threads.invokeAll(List(48) { index -> Callable { tool.analyze(file(index)) } }).map { it.get() }

            replies.forEachIndexed { index, reply ->
                assertThat(reply.errors.single().message).contains("missing${index}x")
            }
        } finally {
            threads.shutdown()
            tool.close()
        }
    }

    @Test
    fun `a request that fails closes the setup, and the next one builds it again`() {
        DetektTool().use { tool ->
            tool.analyze(file(0))
            val broken = Files.writeString(directory.resolve("baseline.xml"), "not a baseline")

            assertThat(runCatching { tool.analyze(file(1, broken.toString())) }.isFailure).isTrue()
            assertThat(tool.analyze(file(2)).reused).isFalse()
            assertThat(tool.analyze(file(3)).reused).isTrue()
        }
    }
}
