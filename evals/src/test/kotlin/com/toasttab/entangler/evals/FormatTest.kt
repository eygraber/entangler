package com.toasttab.entangler.evals

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class FormatTest {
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
    fun `there is no median of no values`() {
        assertThat(median(listOf(4.0, 1.0, 3.0, 2.0))).isEqualTo(2.5)
        assertThat(assertThrows<IllegalStateException> { median(emptyList()) }).hasMessageThat().isEqualTo("no median of no values")
    }
}
