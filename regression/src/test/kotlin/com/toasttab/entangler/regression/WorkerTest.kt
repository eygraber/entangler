package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private const val LAUNCHER = "/opt/entangler (1)/bin/entangle"

class WorkerTest {
    @Test
    fun `the launcher commands a text names are in the order it names them`() {
        val text = "To check: $LAUNCHER check <file>\nTo format: $LAUNCHER format <file>, or $LAUNCHER mode off. Not /bin/entangle sync."

        assertThat(named(text, LAUNCHER)).containsExactly("check", "format", "mode").inOrder()
    }

    @Test
    fun `a text that names another launcher names no commands`() {
        assertThat(named("To check: /opt/entangler/bin/entangle check <file>", LAUNCHER)).isEmpty()
        assertThat(named("To check: /opt/entangler x1y/bin/entangle check <file>", LAUNCHER)).isEmpty()
    }
}
