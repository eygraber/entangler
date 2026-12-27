package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val SPACES = Regex("[ \\n]+")

class ScratchTest {
    @Test
    fun `the typed problems are the problems and a safe call on what cannot be null`() {
        val added = "\n    fun length(text: String): Int = text?.length ?: 0\n"

        assertThat(Scratch.TYPED_PROBLEMS).isEqualTo(Scratch.PROBLEMS.removeSuffix("}\n") + added + "}\n")
    }

    @Test
    fun `the unformatted content is the clean content with other spacing in one line`() {
        val clean = Scratch.CLEAN.lines()
        val unformatted = Scratch.UNFORMATTED.lines()
        val differing = clean.indices.filter { clean[it] != unformatted[it] }

        assertThat(unformatted).hasSize(clean.size)
        assertThat(differing).hasSize(1)
        assertThat(Scratch.UNFORMATTED.replace(SPACES, "")).isEqualTo(Scratch.CLEAN.replace(SPACES, ""))
    }

    @Test
    fun `the conflicted content is the problems with both sides of the function between conflict markers`() {
        val expected =
            """
            package com.example.todo

            class EntanglerRegression {
            <<<<<<< HEAD
                fun now(): Long = java.time.Instant.now().toEpochMilli()
            =======
                fun now(): Long = 0
            >>>>>>> other
            }

            """.trimIndent()

        assertThat(Scratch.CONFLICTED).isEqualTo(expected)
    }
}
