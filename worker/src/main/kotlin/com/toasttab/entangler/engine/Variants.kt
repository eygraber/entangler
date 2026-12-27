package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.CompileError
import java.nio.file.Path
import java.time.Duration

/**
 * Whether [content] names something of a package that one of [entries] has a class of, where [packages] says which packages a
 * jar or a class directory has: the package followed by a dot, as an import and a qualified name have it, or the package the
 * file itself is in. Content that names none of them compiles the same with and without those entries.
 */
internal fun names(content: String, entries: List<Path>, packages: (Path) -> Set<String>): Boolean {
    val own = PACKAGE.find(content)?.groupValues?.get(1)
    return entries.any { entry -> packages(entry).any { it == own || "$it." in content } }
}

/**
 * The compiler errors a file has for the variant [variant] and not for the usual one, as findings that say so. None is left
 * out as code a build has yet to generate: the file compiled for the usual variant against the same generated code.
 */
internal fun elsewhere(errors: List<CompileError>, variant: String): List<Finding> =
    compilerFindings(errors, false).map { it.copy(message = "does not compile for ${variant.replaceFirstChar(Char::lowercase)}: ${it.message}") }

/**
 * Whether a lint model a build [written] then says what a variant compiles against as well as the usual variant's model does,
 * which a build wrote at [usual]: it was written after the project's build script was, at [script], and by the same build as
 * the usual one or a later one. All are in epoch milliseconds.
 */
internal fun current(written: Long, usual: Long, script: Long): Boolean =
    written >= script && written >= usual - SAME_BUILD.toMillis()

private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")

/** How far apart one build writes the lint models of two variants of a project, at most. */
private val SAME_BUILD = Duration.ofMinutes(20)
