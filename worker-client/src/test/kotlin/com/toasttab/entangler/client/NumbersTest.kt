package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class NumbersTest {
    @Test
    fun `a number is fixed at the nearest value, and at the even one of two equally near`() {
        assertThat(0.125.fixed(2)).isEqualTo("0.12")
        assertThat(6.25.fixed(1)).isEqualTo("6.2")
        assertThat(0.5.fixed(0)).isEqualTo("0")
        assertThat(1.5.fixed(0)).isEqualTo("2")
        assertThat(2.5.fixed(0)).isEqualTo("2")
        assertThat(3.5.fixed(0)).isEqualTo("4")
        assertThat(1234.5678.fixed(1)).isEqualTo("1234.6")
        assertThat(1234.0.fixed(1)).isEqualTo("1234.0")
    }

    @Test
    fun `a number that only prints as a tie is fixed by its exact value`() {
        assertThat(2.675.fixed(2)).isEqualTo("2.67")
        assertThat(1.005.fixed(2)).isEqualTo("1.00")
        assertThat(6.35.fixed(1)).isEqualTo("6.3")
        assertThat(0.05.fixed(1)).isEqualTo("0.1")
    }

    @Test
    fun `a negative number that rounds to zero keeps its sign`() {
        assertThat((-0.5).fixed(0)).isEqualTo("-0")
        assertThat((-1.5).fixed(0)).isEqualTo("-2")
    }

    @Test
    fun `a number that is not finite prints as it is`() {
        assertThat(Double.NaN.fixed(1)).isEqualTo("NaN")
        assertThat(Double.POSITIVE_INFINITY.fixed(0)).isEqualTo("Infinity")
    }

    @Test
    fun `the median is the middle value, or the mean of the middle two, and there is none of no values`() {
        assertThat(listOf(3.0, 1.0, 2.0).medianOrNull()).isEqualTo(2.0)
        assertThat(listOf(4.0, 1.0, 3.0, 2.0).medianOrNull()).isEqualTo(2.5)
        assertThat(listOf(7.0).medianOrNull()).isEqualTo(7.0)
        assertThat(emptyList<Double>().medianOrNull()).isNull()
    }
}
