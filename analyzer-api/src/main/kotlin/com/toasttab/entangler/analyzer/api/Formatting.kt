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

/** The result of formatting a file. */
sealed interface Formatting {
    /** No formatter in the build covers the file. */
    data object NotCovered : Formatting

    /** The formatter covers the file and could not format it, for [reason]. */
    class Unable(
        val reason: String
    ) : Formatting

    /**
     * @property content the file as formatting leaves it
     * @property uncorrected what the formatter reports and cannot correct, placed in [content]
     */
    class Done(
        val content: String,
        val uncorrected: List<Finding>
    ) : Formatting {
        /** Each uncorrected error, followed by the line of [content] it is on. */
        fun uncorrectedLines(): List<String> {
            val formatted = content.lines()
            return uncorrected.flatMap { error ->
                val line = formatted.getOrNull(error.line - 1)?.trim()?.take(SHOWN_LENGTH)?.takeIf { it.isNotEmpty() }
                listOfNotNull("${error.rule}: ${error.message.take(SHOWN_LENGTH)}", line?.let { "  $it" })
            }
        }
    }
}

/** The formatting result for a plan that set up no formatter: [Formatting.Unable] with a skip's reason, else [Formatting.NotCovered]. */
fun Plan.formatting(): Formatting =
    (this as? Plan.Skip)?.let { Formatting.Unable(it.reason) } ?: Formatting.NotCovered

/** The rule a finding has when the file is not as the formatter would leave it. */
const val UNFORMATTED = "format"

/** How much of a line or a message is shown. */
const val SHOWN_LENGTH = 240

/**
 * The finding for a file that [by] would rewrite: where [formatted] first differs from [content], and what that line would
 * read. Null when they do not differ.
 */
fun rewritten(analyzer: String, by: String, content: String, formatted: String): Finding? {
    if (formatted == content) {
        return null
    }
    val before = content.lines()
    val after = formatted.lines()
    val first = before.indices.firstOrNull { before[it] != after.getOrNull(it) } ?: before.size
    val reads = after.getOrNull(first)?.trim()?.take(SHOWN_LENGTH)
    val change = if (reads == null) "which it would remove" else "which would read: $reads"
    return Finding(analyzer, UNFORMATTED, "$by would rewrite this file, starting at this line, $change", first + 1, 0)
}
