package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test

private val EVENT: JsonObject =
    Json
        .parseToJsonElement(
            """
            {"event": "PreToolUse", "tool": "Bash", "blocked": false, "took": 0, "note": null, "empty": "", "none": [], "bare": {},
             "tasks": {"asked": ["detekt"], "verdict": "problems found"}, "told": [{"rule": "NewApi"}, {"rule": "MaxLineLength"}], "count": 2}
            """
        ).jsonObject

class JsonTest {
    @Test
    fun `the objects among lines are those that hold one`() {
        val lines = sequenceOf("Reading prompt", "[1, 2]", "", """{"type":"result"}""", """{"type":"error"}""")

        assertThat(objects(lines).map { it.text("type") }).containsExactly("result", "error").inOrder()
    }

    @Test
    fun `text is a string value and nothing else`() {
        assertThat(EVENT.text("event")).isEqualTo("PreToolUse")
        assertThat(EVENT.text("empty")).isEmpty()
        assertThat(EVENT.text("count")).isNull()
        assertThat(EVENT.text("note")).isNull()
        assertThat(EVENT.text("tasks")).isNull()
        assertThat(EVENT.text("absent")).isNull()
    }

    @Test
    fun `child is an object value, and empty where there is none`() {
        assertThat(EVENT.child("tasks").text("verdict")).isEqualTo("problems found")
        assertThat(EVENT.child("told")).isEmpty()
        assertThat(EVENT.child("absent")).isEmpty()
    }

    @Test
    fun `items are an array's elements, and none where there is no array`() {
        assertThat(EVENT.items("told")).hasSize(2)
        assertThat(EVENT.items("tasks")).isEmpty()
        assertThat(EVENT.items("absent")).isEmpty()
    }

    @Test
    fun `a key is had when its value is not null, false, zero or empty`() {
        assertThat(listOf("event", "tasks", "told", "count").filterNot { EVENT.has(it) }).isEmpty()
        assertThat(listOf("blocked", "took", "note", "empty", "none", "bare", "absent").filter { EVENT.has(it) }).isEmpty()
    }
}
