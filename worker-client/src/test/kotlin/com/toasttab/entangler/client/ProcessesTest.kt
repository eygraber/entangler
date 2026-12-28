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

package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private fun sh(script: String): List<String> =
    listOf("/bin/sh", "-c", script)

private val POLL = Duration.ofMillis(10)

class ProcessesTest {
    @TempDir
    lateinit var temporary: Path

    private val directory: Path
        get() = temporary.toRealPath()

    @Test
    fun `a command's output, its error stream and its exit status are kept apart`() {
        assertThat(run(sh("echo out; echo err >&2; exit 3"))).isEqualTo(Ran(3, "out\n", "err\n"))
    }

    @Test
    fun `a command that prints nothing has empty output and errors`() {
        assertThat(run(sh("true"))).isEqualTo(Ran(0, "", ""))
    }

    @Test
    fun `a command is run with its words as given, not split again`() {
        assertThat(run(listOf("/bin/sh", "-c", "printf '%s|' \"$@\"", "sh", "two words", "", "*")).output).isEqualTo("two words||*|")
    }

    @Test
    fun `a command runs in the directory it is given`() {
        assertThat(run(sh("pwd -P"), directory).output.trim()).isEqualTo(directory.toString())
    }

    @Test
    fun `a command given no directory runs in this process's own`() {
        assertThat(run(sh("pwd -P")).output.trim()).isEqualTo(Path.of("").toRealPath().toString())
    }

    @Test
    fun `a command has no input to wait for`() {
        assertThat(run(sh("cat; echo done")).output).isEqualTo("done\n")
    }

    @Test
    fun `a command reads the input it is given and then no more`() {
        assertThat(run(sh("cat; echo done"), input = "one\ntwo é\n").output).isEqualTo("one\ntwo é\ndone\n")
        assertThat(run(sh("wc -c"), input = "é").output.trim()).isEqualTo("2")
    }

    @Test
    fun `more input than a pipe holds comes back whole from a command that prints it as it reads`() {
        val input = "line of input\n".repeat(50000)

        assertThat(run(listOf("cat"), input = input)).isEqualTo(Ran(0, input, ""))
    }

    @Test
    fun `a command may leave its input unread`() {
        val input = "x".repeat(1_000_000)

        assertThat(run(sh("echo done"), input = input)).isEqualTo(Ran(0, "done\n", ""))
        assertThat(run(sh("head -c 3; exit 4"), input = input)).isEqualTo(Ran(4, "xxx", ""))
    }

    @Test
    fun `a command with input runs in its directory and within its limit`() {
        assertThat(run(sh("cat; pwd"), directory, Duration.ofMinutes(1), "in ").output).isEqualTo("in $directory\n")
    }

    @Test
    fun `more output and errors than a pipe holds are read whole`() {
        val ran = run(sh("head -c 300000 /dev/zero | tr '\\0' o; head -c 300000 /dev/zero | tr '\\0' e >&2"))

        assertThat(ran.output).isEqualTo("o".repeat(300000))
        assertThat(ran.errors).isEqualTo("e".repeat(300000))
    }

    @Test
    fun `a command that ends within its limit is run as any other`() {
        assertThat(run(sh("echo out; exit 4"), limit = Duration.ofMinutes(5))).isEqualTo(Ran(4, "out\n", ""))
    }

    @Test
    fun `a command that outlasts its limit is ended, and the failure names it and the limit and has no output`() {
        val thrown = assertThrows<TimedOut> { run(sh("exec sleep 600"), limit = Duration.ofMillis(200)) }

        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh did not end within PT0.2S")
        assertThat(thrown.output).isEmpty()
        thrown.ended.onExit().get()
        assertThat(thrown.ended.isAlive).isFalse()
    }

    @Test
    fun `a command given an environment has that and nothing else`() {
        assertThat(run(sh("echo \"\$GREETING:\$HOME\""), environment = mapOf("GREETING" to "hello")).output).isEqualTo("hello:\n")
        assertThat(run(sh("echo \"\$HOME\"")).output.trim()).isEqualTo(System.getenv("HOME"))
    }

    @Test
    fun `merged output has the errors where they were written, and no errors apart`() {
        assertThat(run(sh("echo one; echo two >&2; echo three; exit 3"), merged = true)).isEqualTo(Ran(3, "one\ntwo\nthree\n", ""))
    }

    @Test
    fun `merged output does not wait for a process the command leaves running`() {
        val release = directory.resolve("release")
        val pid = directory.resolve("pid")
        val waiting = "i=0; while [ ! -e $release ] && [ \$i -lt 6000 ]; do sleep 0.1; i=\$((i+1)); done"

        val ran = run(sh("($waiting) & echo \$! > $pid; echo started"), merged = true)

        val left = ProcessHandle.of(pid.readText().trim().toLong()).orElseThrow()
        assertThat(ran).isEqualTo(Ran(0, "started\n", ""))
        assertThat(left.isAlive).isTrue()
        release.writeText("")
        left.onExit().get()
    }

    @Test
    fun `a merged command that outlasts its limit fails with what it had written`() {
        val written = directory.resolve("written")
        val limit = Duration.ofMillis(500)

        val thrown =
            assertThrows<TimedOut> {
                run(sh("echo started; touch $written; exec sleep 600"), null, limit, "", null, true) { process, _ ->
                    while (!written.exists() && process.isAlive) {
                        Thread.sleep(POLL)
                    }
                    false
                }
            }

        assertThat(thrown.output).isEqualTo("started\n")
        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh did not end within PT0.5S")
        thrown.ended.onExit().get()
    }

    @Test
    fun `a command that succeeded gives what it printed`() {
        assertThat(run(sh("echo out; echo err >&2")).orFail(sh("unused"))).isEqualTo("out\n")
    }

    @Test
    fun `a command that failed throws the words it is named by, its exit status and its errors`() {
        val command = sh("echo out; echo no >&2; exit 2")

        val thrown = assertThrows<IllegalStateException> { run(command).orFail(command) }

        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh -c echo out; echo no >&2; exit 2 ended with 2:\nno\n")
    }
}
