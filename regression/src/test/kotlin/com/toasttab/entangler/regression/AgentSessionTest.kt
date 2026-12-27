package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class AgentSessionTest {
    @Test
    fun `a Claude Code session is the first session id its events name`() {
        val output = """{"type":"system","session_id":"first"}""" + "\n" + """{"type":"result","session_id":"second"}""" + "\n"

        assertThat(sessionOf(output)).isEqualTo("first")
    }

    @Test
    fun `a Codex session is the thread its events name`() {
        assertThat(sessionOf("""{"type":"thread.started","thread_id":"thread"}""")).isEqualTo("thread")
    }

    @Test
    fun `lines that are not events and ids that are empty are passed over`() {
        val output = listOf("Reading prompt", "[1, 2]", """{"session_id":""}""", """{"session_id":"","thread_id":"thread"}""").joinToString("\n")

        assertThat(sessionOf(output)).isEqualTo("thread")
    }

    @Test
    fun `output that names no session has none`() {
        assertThat(sessionOf("")).isNull()
        assertThat(sessionOf("""{"type":"error"}""")).isNull()
    }
}
