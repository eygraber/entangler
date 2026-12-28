package com.toasttab.entangler.bridge.protocol

import java.time.Duration

/** detekt as the worker asks for it. Calls may overlap. */
interface DetektProtocol {
    fun analyze(request: DetektRequest): DetektReply

    /** Closes the setups with or without type resolution that have gone unused for [idle]. Returns how many it closed. */
    fun trim(full: Boolean, idle: Duration): Int

    /** Closes the setups with or without type resolution named [setups] that no request is using. Returns how many it closed. */
    fun release(full: Boolean, setups: List<String>): Int

    /** How many setups with or without type resolution are alive. */
    fun count(full: Boolean): Int
}

/**
 * One file for detekt to analyze.
 *
 * @property setup names the configuration, rule jars and classpath, which requests with the same name share once built
 * @property limit how many setups of this kind to keep
 * @property full whether to run with type resolution
 * @property errorsOnly whether to stop at the file's syntax and compiler errors and run no rules, which only a request with
 * type resolution can ask
 * @property basePath the checkout
 * @property beside other files of the module as they are now, which the file resolves against ahead of the classpath
 * @property plugins the rule jars
 * @property pluginsName names the contents of the rule jars
 * @property jvmTarget null for detekt's own
 * @property compiler what else the file's source set is compiled with, which only a request with type resolution reads
 * @property baseline the baseline to leave out what it lists, or null for none
 */
class DetektRequest(
    val setup: String,
    val limit: Int,
    val full: Boolean,
    val errorsOnly: Boolean,
    val basePath: String,
    val relPath: String,
    val content: String,
    val beside: List<DetektSource>,
    val configs: List<String>,
    val buildUponDefaultConfig: Boolean,
    val plugins: List<String>,
    val pluginsName: String,
    val classpath: List<String>,
    val friends: List<String>,
    val jvmTarget: String?,
    val compiler: DetektCompiler,
    val baseline: String?,
)

/**
 * What the Kotlin compile task of a source set gives the compiler, beside the classpath and the JVM target.
 *
 * @property languageVersion null for the compiler's own, as is [apiVersion]
 * @property arguments the compiler arguments, opt-ins and explicit API mode among them
 * @property plugins the jars of the compiler plugins
 * @property pluginOptions each as `plugin:<plugin id>:<key>=<value>`
 * @property pluginsWhole whether every jar of the plugins is there, without which none is loaded
 */
class DetektCompiler(
    val languageVersion: String?,
    val apiVersion: String?,
    val arguments: List<String>,
    val plugins: List<String>,
    val pluginOptions: List<String>,
    val pluginsWhole: Boolean,
) {
    companion object {
        /** The compiler as it is without a compile task's settings. */
        val PLAIN = DetektCompiler(null, null, emptyList(), emptyList(), emptyList(), true)
    }
}

/** A file's content at [relPath] under the checkout. */
class DetektSource(
    val relPath: String,
    val content: String
)

/**
 * @property issues what the rules report as errors and nothing suppresses
 * @property errors the file's syntax error or each of its compiler errors, with which a request with type resolution has no issues
 * @property reused whether an earlier request built the setup
 */
class DetektReply(
    val issues: List<DetektIssue>,
    val errors: List<CompileError>,
    val reused: Boolean,
)

data class DetektIssue(
    val rule: String,
    val message: String,
    val line: Int,
    val column: Int,
)

/**
 * @property kind the compiler's name for the kind of error, or [SYNTAX] for a file that does not parse
 */
data class CompileError(
    val line: Int,
    val column: Int,
    val message: String,
    val kind: String,
) {
    companion object {
        const val SYNTAX = "SYNTAX"
    }
}
