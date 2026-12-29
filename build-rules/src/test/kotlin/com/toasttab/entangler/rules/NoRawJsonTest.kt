/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.rules

import com.google.common.truth.Truth.assertThat
import dev.detekt.api.Config
import dev.detekt.test.lint
import org.junit.jupiter.api.Test

private fun lines(code: String): List<Int> =
    NoRawJson(Config.empty).lint(code, compile = false).map { it.entity.location.source.line }

class NoRawJsonTest {
    @Test
    fun `a tree type or builder the file imports is reported where it is used, and not where it is imported`() {
        val code =
            """
            import kotlinx.serialization.json.JsonArray
            import kotlinx.serialization.json.JsonElement
            import kotlinx.serialization.json.JsonObject
            import kotlinx.serialization.json.JsonPrimitive
            import kotlinx.serialization.json.buildJsonArray
            import kotlinx.serialization.json.buildJsonObject

            fun empty(): JsonObject =
                buildJsonObject {}

            fun none() =
                buildJsonArray {}

            fun text(element: JsonElement) =
                (element as? JsonPrimitive)?.content ?: JsonArray(emptyList()).toString()
            """.trimIndent()

        assertThat(lines(code)).containsExactly(8, 9, 12, 14, 15, 15).inOrder()
    }

    @Test
    fun `a tree type imported by another name, or with the whole package, is reported where it is used`() {
        val renamed =
            """
            import kotlinx.serialization.json.JsonObject as Tree

            fun size(json: Tree): Int = json.size
            """.trimIndent()
        val whole =
            """
            import kotlinx.serialization.json.*

            fun size(json: JsonObject): Int = json.size
            """.trimIndent()

        assertThat(listOf(renamed, whole).map(::lines)).containsExactly(listOf(3), listOf(3)).inOrder()
    }

    @Test
    fun `a use in a declaration that is marked as permitted is not reported, and one beside it is`() {
        val code =
            """
            import kotlinx.serialization.json.JsonObject

            @Suppress("NoRawJson")
            fun size(json: JsonObject): Int = json.size

            fun keys(json: JsonObject): Set<String> = json.keys
            """.trimIndent()

        assertThat(lines(code)).containsExactly(6)
    }

    @Test
    fun `a tree type named in full is reported`() {
        val code =
            """
            fun size(json: kotlinx.serialization.json.JsonObject): Int = json.size

            fun all(): List<kotlinx.serialization.json.JsonElement> = emptyList()
            """.trimIndent()

        assertThat(lines(code)).containsExactly(1, 3).inOrder()
    }

    @Test
    fun `a builder called by its full name is reported`() {
        val code =
            """
            val empty = kotlinx.serialization.json.buildJsonObject {}
            """.trimIndent()

        assertThat(lines(code)).containsExactly(1)
    }

    @Test
    fun `parsing text to a tree is reported`() {
        val code =
            """
            import kotlinx.serialization.json.Json

            val parsed = Json.parseToJsonElement("{}")
            """.trimIndent()

        assertThat(lines(code)).containsExactly(3)
    }

    @Test
    fun `a serializable class decoded from text is not reported`() {
        val code =
            """
            import kotlinx.serialization.Serializable
            import kotlinx.serialization.json.Json

            @Serializable
            class Put(val to: String)

            class JsonObject

            val put = Json.decodeFromString(Put.serializer(), "{}")
            val own = JsonObject()
            """.trimIndent()

        assertThat(lines(code)).isEmpty()
    }
}
