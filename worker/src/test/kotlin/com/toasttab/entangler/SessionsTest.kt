package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.session.introduced
import com.toasttab.entangler.session.keys
import org.junit.jupiter.api.Test

private const val BEFORE = "fun a() = 1\nfun b() = 2\n"
private val magic = Finding("detekt", "MagicNumber", "magic", 2, 11)

class SessionsTest {
    @Test
    fun `a finding that only moved is not introduced`() {
        val moved = magic.copy(line = 4)

        assertThat(introduced(listOf(moved), "\n\n$BEFORE", listOf(magic), BEFORE)).isEmpty()
    }

    @Test
    fun `a finding on a changed line is introduced`() {
        val after = "fun a() = 1\nfun b() = 3\n"

        assertThat(introduced(listOf(magic), after, listOf(magic), BEFORE)).containsExactly(magic)
    }

    @Test
    fun `a second copy of an existing finding is introduced once`() {
        val after = "${BEFORE}fun b() = 2\n"
        val copy = magic.copy(line = 3)

        assertThat(introduced(listOf(magic, copy), after, listOf(magic), BEFORE)).containsExactly(copy)
    }

    @Test
    fun `a new file has no baseline`() {
        assertThat(introduced(listOf(magic), BEFORE, emptyList(), null)).containsExactly(magic)
    }

    @Test
    fun `findings that differ only by message on one line get separate keys`() {
        val first = Finding("detekt", "UndocumentedPublicProperty", "The property A is missing documentation.", 1, 19)
        val second = first.copy(message = "The property B is missing documentation.", column = 22)

        assertThat(keys(listOf(first, second), listOf("enum class Mode { A, B }")).toSet().size).isEqualTo(2)
    }

    @Test
    fun `identical findings on identical lines get separate keys`() {
        val lines = listOf("val x = 5", "val x = 5")

        assertThat(keys(listOf(magic.copy(line = 1), magic.copy(line = 2)), lines).toSet().size).isEqualTo(2)
    }
}
