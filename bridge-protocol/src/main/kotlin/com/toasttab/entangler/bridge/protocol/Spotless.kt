package com.toasttab.entangler.bridge.protocol

/** One Spotless format as the worker asks for it to be applied. Calls may overlap. */
interface SpotlessProtocol {
    fun format(request: SpotlessRequest): SpotlessReply
}

/**
 * @property path the file's real path
 * @property root the checkout the file is in
 * @property ending the line ending the format leaves
 * @property steps the format's steps, in its order
 * @property configs each settings file a step may read for the file besides those the steps name, with a name for what it holds now
 */
class SpotlessRequest(
    val content: String,
    val path: String,
    val root: String,
    val ending: String,
    val steps: List<Step>,
    val configs: Map<String, String>,
) {
    /**
     * @property bytes the step as the sync wrote it
     * @property local for each file of the checkout that the step names, relative to the checkout, the file to read in its place
     * @property file for a step that reads the file it is handed and not the content, a file that holds the content, or else null
     */
    class Step(
        val name: String,
        val id: String,
        val bytes: ByteArray,
        val local: Map<String, String>,
        val file: String?,
    )
}

sealed interface SpotlessReply

/**
 * @property content the file as the format leaves it
 * @property changed the names of the steps that rewrote it
 * @property lints what a step reports and cannot correct, placed in [content]
 * @property failed the steps that could not work on the content at all
 */
class SpotlessFormatted(
    val content: String,
    val changed: List<String>,
    val lints: List<SpotlessLint>,
    val failed: List<SpotlessFailure>,
) : SpotlessReply

/** A step of the format could not be read, for [reason], so nothing was formatted. */
class SpotlessUnreadable(
    val reason: String,
) : SpotlessReply

data class SpotlessLint(
    val line: Int,
    val code: String,
    val detail: String,
)

data class SpotlessFailure(
    val step: String,
    val reason: String,
)
