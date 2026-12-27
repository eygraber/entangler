package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val SPACES = Regex("[ \\n]+")

class ScratchTest {
    @Test
    fun `the scratch file is a Kotlin file of its class in the module's package`() {
        assertThat(Scratch.RELATIVE).isEqualTo("app/src/main/kotlin/com/example/todo/EntanglerRegression.kt")
        assertThat(Scratch.SOURCE_DIRECTORY).endsWith(Scratch.PACKAGE.replace('.', '/'))
        assertThat(Scratch.SOURCE_DIRECTORY).startsWith(Scratch.MODULE.removePrefix(":") + "/src/main/")
        listOf(Scratch.PROBLEMS, Scratch.TYPED_PROBLEMS, Scratch.CLEAN, Scratch.UNFORMATTED, Scratch.CONFLICTED).forEach {
            assertThat(it).startsWith("package ${Scratch.PACKAGE}\n")
            assertThat(it).contains("class ${Scratch.NAME} {\n")
            assertThat(it).endsWith("}\n")
        }
    }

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
    fun `the clean content documents its class and its function and calls nothing newer than the app's oldest Android`() {
        assertThat(Scratch.CLEAN.lines().filter { it.trim().startsWith("/**") }).hasSize(2)
        assertThat(Scratch.CLEAN).doesNotContain("java.time")
        assertThat(Scratch.PROBLEMS).contains("java.time.Instant.now()")
        assertThat(Scratch.PROBLEMS).doesNotContain("/**")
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

    @Test
    fun `the tasks an agent is told to skip are the check tasks and the format task, which the analyzers repeat`() {
        assertThat(Scratch.CHECK_TASKS).containsExactly("spotlessCheck", "detekt").inOrder()
        assertThat(Scratch.FORMAT_TASK).isEqualTo("spotlessApply")
        assertThat(Scratch.ANALYZERS).containsExactly("lint", "detekt-tr", "detekt", "spotless").inOrder()
    }
}
