package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.CompileError

/**
 * Compiler errors as findings, for a file whose errors a build would report too. While a build may have code yet to generate,
 * which [generating] says, a reference that does not resolve is left out with whatever else is on its line: that is how such
 * code shows, and no error of another kind comes of it.
 */
internal fun compilerFindings(errors: List<CompileError>, generating: Boolean): List<Finding> {
    val unresolved = errors.filter { error -> UNGENERATED.any(error.kind::startsWith) }.mapTo(mutableSetOf()) { it.line }
    return errors.filter { !generating || it.line !in unresolved }
        .map { Finding(COMPILER, it.kind, it.message.replace(LINE_BREAKS, " ").take(MESSAGE_LENGTH), it.line, it.column) }
        .sortedWith(compareBy({ it.line }, { it.column }, { it.rule }))
}

private const val COMPILER = "kotlin"

/** How the compiler names the errors that code a build has yet to generate causes: a name or a class that is not there. */
private val UNGENERATED = listOf("UNRESOLVED", "MISSING_DEPENDENCY")
private val LINE_BREAKS = Regex("\\s*\\R\\s*")
private const val MESSAGE_LENGTH = 240
