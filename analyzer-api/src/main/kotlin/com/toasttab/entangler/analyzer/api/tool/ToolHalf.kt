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

package com.toasttab.entangler.analyzer.api.tool

import java.time.Duration

/**
 * The half of an analyzer that runs the tool's own code, in a class loader of its own over the tool's jars. The other half
 * plans runs in the worker's class loader and asks this one through this interface, whose classes both halves load from the
 * worker. Calls may overlap.
 *
 * A tool half is named in `META-INF/services` of its jar and has a constructor without parameters. One that is
 * [AutoCloseable] is closed with its class loader.
 *
 * @param S the tool's own settings for a request, of a type in a package of its own that both halves load from the worker too
 */
interface ToolHalf<S> {
    /** Throws when the tool did not analyze the content it was given. */
    fun analyze(request: ToolRequest<S>): ToolReply

    /** Closes the environments that have gone unused for [idle]. Returns how many it closed. */
    fun trim(idle: Duration): Int

    /** Closes the environments named [environments] that no request is using. Returns how many it closed. */
    fun release(environments: List<String>): Int

    /** How many environments are alive. */
    fun count(): Int
}

/**
 * One file for a tool to analyze.
 *
 * @property path the file as the tool is to know it
 * @property content what the file holds, whatever is on disk
 * @property checkout the checkout the file is in
 * @property environment names everything the tool keeps alive between requests for this one, which requests with the same
 * name share once it is built. Empty for a tool that keeps nothing by name
 * @property limit how many environments to keep
 * @property settings additional settings in the tool’s own format
 */
class ToolRequest<S>(
    val path: String,
    val content: String,
    val checkout: String,
    val environment: String,
    val limit: Int,
    val settings: S,
)

/** How far a tool vouches for what it replies. One of the three values here, which an enum's own methods would not let be shared. */
class ToolOutcome private constructor(
    private val name: String
) {
    override fun toString(): String =
        name

    companion object {
        /** The findings are what the tool finds in the file. */
        @JvmField
        val TOLD = ToolOutcome("TOLD")

        /** The tool ran and cannot tell: what it found is not to be trusted, and the note says why. */
        @JvmField
        val UNSURE = ToolOutcome("UNSURE")

        /** The tool could not work on the file, and the note says why. */
        @JvmField
        val UNABLE = ToolOutcome("UNABLE")
    }
}

/**
 * A tool’s analysis result for a file.
 *
 * @property outcome how far the tool vouches for the rest
 * @property note why the tool cannot tell or could not work, or what it left unchecked
 * @property findings what the tool reports in the file
 * @property errors the file's syntax error or each of its compiler errors
 * @property rewrite the file as the tool formats it, or null from a tool that formats nothing
 * @property reused whether an earlier request built the environment
 */
class ToolReply(
    val outcome: ToolOutcome,
    val note: String?,
    val findings: List<ToolFinding>,
    val errors: List<CompileError>,
    val rewrite: Rewrite?,
    val reused: Boolean,
)

/**
 * One thing a tool reports.
 *
 * @property rule the tool's name for the rule it breaks
 * @property message the tool’s description of the finding
 * @property file the file it is in, as the tool names it
 * @property line 1-based, or 0 when unknown, as is [column]
 * @property severity as the tool names it
 */
data class ToolFinding(
    val rule: String,
    val message: String,
    val file: String,
    val line: Int,
    val column: Int,
    val severity: String,
)

/**
 * An error that keeps a file from compiling, at [line] and [column].
 *
 * @property message the compiler’s description of the error
 * @property kind the compiler's name for the kind of error, or [SYNTAX] for a file that does not parse
 */
data class CompileError(
    val line: Int,
    val column: Int,
    val message: String,
    val kind: String,
) {
    companion object {
        /** The [kind] of an error in a file that does not parse. */
        const val SYNTAX = "SYNTAX"
    }
}

/**
 * A file as a tool formats it.
 *
 * @property content the file as formatting leaves it
 * @property by the names of the tool's parts that rewrote it
 */
class Rewrite(
    val content: String,
    val by: List<String>,
)
