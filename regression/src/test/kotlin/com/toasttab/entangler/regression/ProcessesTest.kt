package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

private fun sh(script: String): List<String> =
    listOf("/bin/sh", "-c", script)

private fun childrenLeft(within: Duration): List<ProcessHandle> {
    val deadline = Instant.now() + within
    while (Instant.now() < deadline && ProcessHandle.current().children().anyMatch { it.isAlive }) {
        Thread.sleep(Duration.ofMillis(20))
    }
    return ProcessHandle.current().children().filter { it.isAlive }.toList()
}

class ProcessesTest {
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
        val directory = Files.createTempDirectory("processes").toRealPath()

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
    fun `a command that outlasts its limit is ended and the failure names it and the limit`() {
        val thrown = assertThrows<IllegalStateException> { run(sh("exec sleep 600"), limit = Duration.ofMillis(200)) }

        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh did not end within PT0.2S")
        assertThat(childrenLeft(Duration.ofSeconds(30))).isEmpty()
    }

    @Test
    fun `a command that succeeds gives what it printed`() {
        assertThat(succeed(sh("echo out; echo err >&2"))).isEqualTo("out\n")
    }

    @Test
    fun `a command that is to succeed runs in the directory it is given`() {
        val directory = Files.createTempDirectory("processes").toRealPath()

        assertThat(succeed(sh("pwd -P"), directory).trim()).isEqualTo(directory.toString())
    }

    @Test
    fun `a command that fails throws its words, its exit status and its errors`() {
        val thrown = assertThrows<IllegalStateException> { succeed(sh("echo out; echo no >&2; exit 2")) }

        assertThat(thrown).hasMessageThat().isEqualTo("/bin/sh -c echo out; echo no >&2; exit 2 ended with 2:\nno\n")
    }
}
