package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class PulseTest {
    @Test
    fun `the rest of a period is what the busy time leaves of it`() {
        assertThat(rest(Duration.ofMillis(2), Duration.ofMillis(10))).isEqualTo(Duration.ofMillis(8))
        assertThat(rest(Duration.ofMillis(10), Duration.ofMillis(10))).isEqualTo(Duration.ZERO)
        assertThat(rest(Duration.ofMillis(12), Duration.ofMillis(10))).isEqualTo(Duration.ZERO)
    }

    @Test
    fun `spinning takes the time it is given`() {
        assertThat(timed { spin(Duration.ofMillis(10)) }.first).isAtLeast(10.0)
        assertThat(timed { spin(Duration.ZERO) }.first).isLessThan(1000.0)
    }

    @Test
    fun `the pulse beats for as long as it is going, busy and then at rest`() {
        var beats = 0

        val (millis, result) = timed { Pulse { beats++ < 3 }.test(listOf("2000", "10000")) }

        assertThat(result.statusCode).isEqualTo(0)
        assertThat(beats).isEqualTo(4)
        assertThat(millis).isAtLeast(30.0)
    }

    @Test
    fun `the pulse needs both times as whole microseconds`() {
        assertThat(Pulse { false }.test(listOf("2000")).statusCode).isEqualTo(1)
        assertThat(Pulse { false }.test(listOf("2000", "soon")).statusCode).isEqualTo(1)
    }
}
