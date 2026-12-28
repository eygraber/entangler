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

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.COMPILER
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.SHOWN_LENGTH
import com.toasttab.entangler.analyzer.api.tool.CompileError

/**
 * Compiler errors as findings, for a file whose errors a build would report too. While a build may have code yet to generate,
 * which [generating] says, a file with a reference that does not resolve has none: that is how such code shows, and what the
 * compiler cannot type for want of it gives errors of other kinds on other lines.
 */
internal fun compilerFindings(errors: List<CompileError>, generating: Boolean): List<Finding> {
    if (generating && errors.any { error -> UNGENERATED.any(error.kind::startsWith) }) {
        return emptyList()
    }
    return errors
        .map { Finding(COMPILER, it.kind, it.message.replace(LINE_BREAKS, " ").take(SHOWN_LENGTH), it.line, it.column) }
        .sortedWith(compareBy({ it.line }, { it.column }, { it.rule }))
}

/** How the compiler names the errors that code a build has yet to generate causes: a name or a class that is not there. */
private val UNGENERATED = listOf("UNRESOLVED", "MISSING_DEPENDENCY")

/** A line break in a message, with the white space around it. */
internal val LINE_BREAKS = Regex("\\s*\\R\\s*")
