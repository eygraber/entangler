package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class MainTest {
    @Test
    fun `the program has a command for each benchmark`() {
        val result = bench(FakeWorker().client) { emptySequence() }.test("--help")

        assertThat(result.statusCode).isEqualTo(0)
        assertThat(
            Regex("^ {2}([a-z-]+) ", RegexOption.MULTILINE).findAll(result.stdout.substringAfter("Commands:")).map {
                it.groupValues[1]
            }.toList()
        )
            .containsExactly(
                "analyzers",
                "burst",
                "consistency",
                "coverage",
                "cycle",
                "git",
                "hooks",
                "idle",
                "jfr-owners",
                "jfr-tree",
                "load",
                "locks",
                "pulse",
                "rules",
                "threads",
            ).inOrder()
    }

    @Test
    fun `a command reads the lines the program is given`() {
        val result = bench(FakeWorker().client) { LISTING.lineSequence() }.test(listOf("jfr-owners", "main", "Main", "example"))

        assertThat(result.stdout).isEqualTo("samples under Main: 1\n100.0%  (none)\n")
    }

    @Test
    fun `a command that is not there is refused`() {
        assertThat(bench(FakeWorker().client) { emptySequence() }.test("nothing").statusCode).isEqualTo(1)
    }
}
