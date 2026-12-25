package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.SessionHistory
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

private val IDLE = Duration.ofMinutes(30)

class SessionHistoryTest {
    private var now = Instant.EPOCH
    private val history = SessionHistory(IDLE) { now }

    @Test
    fun `a run in a session that was there says nothing`() {
        history.note("lint:a", "lint:app", true)

        assertThat(history.note("lint:a", "lint:app", false)).isNull()
    }

    @Test
    fun `the first session for a purpose is a first use`() {
        assertThat(history.note("lint:a", "lint:app", true)).isEqualTo("first use")
        assertThat(history.note("lint:b", "lint:other", true)).isEqualTo("first use")
    }

    @Test
    fun `another session for the same purpose means its inputs changed`() {
        history.note("lint:a", "lint:app", true)

        assertThat(history.note("lint:b", "lint:app", true)).isEqualTo("inputs changed")
    }

    @Test
    fun `a session built again soon after its last use was evicted`() {
        history.note("lint:a", "lint:app", true)
        now += IDLE - Duration.ofMillis(1)

        assertThat(history.note("lint:a", "lint:app", true)).isEqualTo("evicted")
    }

    @Test
    fun `a session built again after the idle limit was closed idle`() {
        history.note("lint:a", "lint:app", true)
        now += Duration.ofSeconds(1)
        history.note("lint:a", "lint:app", false)
        now += IDLE

        assertThat(history.note("lint:a", "lint:app", true)).isEqualTo("closed idle")
    }
}
