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

package com.toasttab.entangler.harness

/** What a tool call does that the worker follows. */
sealed interface ToolCall {
    /** Runs [command] in a shell, in [directory] when the call names one other than the session's. */
    data class Shell(
        val command: String?,
        val directory: String? = null
    ) : ToolCall

    /** Reads the file at [path]. */
    data class Read(
        val path: String
    ) : ToolCall

    /** Writes [content] to the file at [path]. */
    data class Write(
        val path: String,
        val content: String
    ) : ToolCall

    /** Makes [replacements] in the file at [path], in order. */
    data class Edit(
        val path: String,
        val replacements: List<Replacement>
    ) : ToolCall

    /** Changes the files at [paths] in a way that is not known before the call runs. */
    data class Change(
        val paths: List<String>
    ) : ToolCall

    /** Reads and writes no file the worker follows. */
    data object Other : ToolCall
}

/** Text to replace in a file: the first [old] with [new], or every one when [all] is set. */
data class Replacement(
    val old: String,
    val new: String,
    val all: Boolean = false
) {
    /** [text] with the replacement made, or null when [old] is not in it. */
    fun apply(text: String): String? =
        when {
            old !in text -> null
            all -> text.replace(old, new)
            else -> text.replaceFirst(old, new)
        }
}
