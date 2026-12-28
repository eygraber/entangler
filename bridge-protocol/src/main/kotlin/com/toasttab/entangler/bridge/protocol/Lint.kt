package com.toasttab.entangler.bridge.protocol

import java.time.Duration

/** Android lint as the worker asks for it. Calls for different environments may overlap. */
interface LintProtocol {
    /** Throws when lint did not analyze the content it was given: the report of such a run must not be used. */
    fun analyze(request: LintRequest): LintReply

    /** Closes the compiler environments that have gone unused for [idle]. Returns how many it closed. */
    fun trim(idle: Duration): Int

    /** Closes the compiler environments named [environments] that no request is using. Returns how many it closed. */
    fun release(environments: List<String>): Int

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
 * @property beside other Kotlin files of the module, which lint reads as source in place of their compiled classes
 * @property checkTestSources whether every check also runs on test sources, as the build's lint options say
 * @property everyResource whether the lint project lists every XML resource file its module's checks across resources read
 * @property mergedManifest whether the manifest the lint project lists is the one a build would merge for the module
 * @property sourceSet what kind of sources lint takes a Kotlin file for, by the name lint has for the kind
 * @property resources the directories lint looks the module's resources up in for a Kotlin file
 * @property resourcesStamp names what [resources] hold
 * @property backported the files that list what the build desugars, when it desugars the core library
 */
class LintRequest(
    val args: List<String>,
    val environment: String,
    val limit: Int,
    val empty: String,
    val path: String,
    val content: String,
    val beside: List<LintSource>,
    val checkTestSources: Boolean,
    val everyResource: Boolean,
    val mergedManifest: Boolean,
    val sourceSet: String,
    val resources: List<String>,
    val resourcesStamp: String,
    val backported: List<String>,
)

/** A file's content at [path]. */
class LintSource(
    val path: String,
    val content: String
)

/**
 * @property exit lint's exit code
 * @property reused whether an earlier run built the environment
 * @property mergedManifest whether a check read the module's merged manifest
 * @property gathered the issues whose checks gathered what they found for a judgment across the files of an application
 * @property leftOut the issues of error severity not checked because their checks list the module's files, of which the run has one
 */
class LintReply(
    val exit: Int,
    val reused: Boolean,
    val mergedManifest: Boolean,
    val gathered: List<String>,
    val leftOut: List<String>,
)
