package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class JsonTest {
    @Test
    fun `one json object is read without waiting for the stream to end`() {
        val stream = ByteArrayInputStream("""  {"a":"}\"{","b":{"c":1}}{"next":true}""".toByteArray())

        assertThat(readJsonObject(stream)).isEqualTo("""{"a":"}\"{","b":{"c":1}}""")
        assertThat(readJsonObject(stream)).isEqualTo("""{"next":true}""")
        assertThat(readJsonObject(stream)).isNull()
    }
}
