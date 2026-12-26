package com.toasttab.entangler.bridge.protocol

import java.time.Duration

/** Android lint as the worker asks for it. Calls for different environments may overlap. */
interface LintProtocol {
    fun analyze(request: LintRequest): LintReply

    /** Closes the compiler environments that have gone unused for [idle]. Returns how many it closed. */
    fun trim(idle: Duration): Int

    /** How many compiler environments are alive. */
    fun count(): Int
}

/**
 * One file for lint to analyze, which writes its report where [args] say.
 *
 * @property args lint's command line
 * @property environment names everything the compiler environment is built from
 * @property limit how many environments to keep
 * @property empty an existing empty directory
 * @property path the file as the lint project lists it
 * @property checkTestSources whether every check also runs on test sources, as the build's lint options say
 */
class LintRequest(
    val args: List<String>,
    val environment: String,
    val limit: Int,
    val empty: String,
    val path: String,
    val content: String,
    val checkTestSources: Boolean,
)

/**
 * @property exit lint's exit code
 * @property reused whether an earlier run built the environment
 * @property served whether lint analyzed the content it was given. The report of a run that did not must not be used.
 */
class LintReply(
    val exit: Int,
    val reused: Boolean,
    val served: Boolean,
)
