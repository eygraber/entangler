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

package com.toasttab.entangler.analyzer.api

import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * Decodes the section into the analyzer’s own class for the fields reported by its sync reader. Ignores unknown fields,
 * replaces null with the default for required values, and reads numbers and booleans as text where text is expected. Throws
 * a `SerializationException` for an incompatible shape, causing the section to be omitted.
 */
inline fun <reified T> JsonObject.reported(): T =
    REPORTS.decodeFromJsonElement<T>(this)

/** Files under [path], relative to the checkout, as a sync reports them: those [includes] match and [excludes] do not. */
@Serializable
class TreeReport @SkippedByGeneratedSerializer constructor() {
    val path: String = ""
    val includes: List<String> = emptyList()
    val excludes: List<String> = emptyList()
}

@PublishedApi
internal val REPORTS =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }
