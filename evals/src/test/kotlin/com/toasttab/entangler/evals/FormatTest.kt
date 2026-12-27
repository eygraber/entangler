package com.toasttab.entangler.evals

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class FormatTest {
    @Test
    fun `a number is fixed at the nearest value, and at the even one of two equally near`() {
        assertThat(fixed(0.125, 2)).isEqualTo("0.12")
        assertThat(fixed(2.5, 0)).isEqualTo("2")
        assertThat(fixed(3.5, 0)).isEqualTo("4")
        assertThat(fixed(1234.5678, 1)).isEqualTo("1234.6")
    }

    @Test
    fun `a number that only prints as a tie is fixed by its exact value`() {
        assertThat(fixed(2.675, 2)).isEqualTo("2.67")
        assertThat(fixed(1.005, 2)).isEqualTo("1.00")
        assertThat(fixed(0.05, 1)).isEqualTo("0.1")
    }

    @Test
    fun `a negative number that rounds to zero keeps its sign`() {
        assertThat(fixed(-0.5, 0)).isEqualTo("-0")
        assertThat(fixed(-1.5, 0)).isEqualTo("-2")
    }

    @Test
    fun `rounding gives the number that fixing prints`() {
        assertThat(rounded(2.675, 2)).isEqualTo(2.67)
        assertThat(rounded(1.005, 1)).isEqualTo(1.0)
    }

    @Test
    fun `dollars have two places, and a missing cost has no rate`() {
        assertThat(dollars(0.4321)).isEqualTo("$0.43")
        assertThat(dollars(null)).isEqualTo("no rate")
    }

    @Test
    fun `the median is the middle value, or the mean of the two middle ones`() {
        assertThat(median(listOf(3.0, 1.0, 2.0))).isEqualTo(2.0)
        assertThat(median(listOf(4.0, 1.0, 3.0, 2.0))).isEqualTo(2.5)
        assertThrows<IllegalStateException> { median(emptyList()) }
    }

    @Test
    fun `a table has a header, a rule and a line for each row, and ends with an empty line`() {
        assertThat(table(listOf("A", "B"), listOf(listOf("x", 1), listOf("y", 2)))).isEqualTo("| A | B |\n|---|---|\n| x | 1 |\n| y | 2 |\n\n")
        assertThat(table(listOf("A"), emptyList())).isEqualTo("| A |\n|---|\n\n")
    }
}
