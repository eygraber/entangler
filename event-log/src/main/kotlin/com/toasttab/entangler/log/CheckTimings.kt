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

package com.toasttab.entangler.log

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * What one analyzer made of a timed check.
 *
 * @property analyzer the analyzer's id
 * @property outcome how its run ended
 * @property cached whether the result was one the worker already had
 * @property runMicros the time inside the analyzer
 * @property totalMicros the time from the request to the analyzer's result
 * @property note what the analyzer said went wrong, or null when nothing did
 * @property found each finding as its line, column, rule and message
 */
@Serializable
data class TimedAnalysis(
    val analyzer: String,
    val outcome: String,
    val cached: Boolean,
    val runMicros: Long,
    val totalMicros: Long,
    val note: String?,
    val found: List<String>,
)

/**
 * The worker's reply to a timed check of one file's content: what each analyzer found and where the time went, or the
 * [error] that kept the file from being checked.
 *
 * @property analyses what each analyzer made of the check, or null when the file was not checked
 */
@Serializable
data class CheckTimings(
    val analyses: List<TimedAnalysis>? = null,
    val error: String? = null
) {
    /** The reply as the worker prints it. */
    fun print(): String =
        TIMINGS.encodeToString(serializer(), this)

    companion object {
        /** The reply in [text], or null when it is not one. */
        fun read(text: String): CheckTimings? =
            try {
                TIMINGS.decodeFromString(serializer(), text)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
    }
}

private val TIMINGS =
    Json {
        ignoreUnknownKeys = true
    }
