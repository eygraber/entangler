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
