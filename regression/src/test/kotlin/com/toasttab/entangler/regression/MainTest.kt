package com.toasttab.entangler.regression

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val COMMANDS = listOf("against-gradle", "shell-session", "agent-session")

class MainTest {
    @Test
    fun `the program has the three regression commands`() {
        assertThat(regression().registeredSubcommandNames()).containsExactlyElementsIn(COMMANDS).inOrder()
    }

    @Test
    fun `help lists each command under what the program does`() {
        val result = regression().test("--help")

        assertThat(result.statusCode).isEqualTo(0)
        assertThat(result.stdout).contains("Usage: regression")
        assertThat(result.stdout).contains("Runs entangler against the to-do app")
        COMMANDS.forEach { assertThat(result.stdout).contains(it) }
    }

    @Test
    fun `a command that is not one of them fails and runs nothing`() {
        val result = regression().test("gradle-session")

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stdout).isEmpty()
        assertThat(result.stderr).contains("no such subcommand gradle-session")
    }

    @Test
    fun `an option the program does not have fails`() {
        val result = regression().test("--verbose shell-session")

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).contains("no such option --verbose")
    }

    @Test
    fun `each command's help describes it without running it`() {
        val described = COMMANDS.map { regression().test("$it --help") }

        assertThat(described.map { it.statusCode }).containsExactly(0, 0, 0)
        assertThat(described.map { it.stdout.lines().first() }.zip(COMMANDS).filterNot { (usage, name) -> name in usage }).isEmpty()
        assertThat(described[0].stdout).contains("What entangler says of a module's files")
        assertThat(described[1].stdout).contains("No model is called.")
        assertThat(described[2].stdout).contains("A real agent")
    }
}
