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

package com.toasttab.entangler.cli

/**
 * How a command that judges files ended. The launcher reads [said] in the last line the command prints and exits with the
 * value it stands for.
 */
internal enum class Ending(
    val said: String
) {
    /** Every file was judged and nothing is wrong. */
    PASSED("passed"),

    /** Something is wrong in a file. */
    FOUND("found problems"),

    /** A file could not be judged. */
    INCOMPLETE("incomplete"),

    /** A path could not be worked on. */
    FAILED("failed"),
}

/**
 * The last line [command] prints: how it ended, the [counts] behind that, and what there is to do [next] before it is run
 * again, when anything is.
 */
internal fun ending(command: String, ending: Ending, counts: List<String>, next: List<String> = emptyList()): String {
    val then = if (next.isEmpty()) "" else ". Next: ${next.joinToString("; ")}, then run it again."
    return "entangler: $command ${ending.said}: ${counts.joinToString(", ")}$then\n"
}

/** [number] of what is called [one], in the plural unless there is one. */
internal fun counted(number: Int, one: String): String =
    "$number ${if (number == 1) one else "${one}s"}"
