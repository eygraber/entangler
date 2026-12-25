package com.toasttab.entangler.sync

import org.gradle.api.DefaultTask
import java.io.File
import java.io.Serializable
import java.nio.charset.Charset

/** Stands in for the Spotless extension, which keeps its formats in a field. */
internal class SpotlessExtension(
    private val formats: Map<String, FormatExtension>
) {
    val lineEndings = "UNIX"
    val encoding: Charset = Charsets.UTF_8
}

/** Stands in for one Spotless format, which keeps what it covers and how it leaves a file in fields. */
internal class FormatExtension(
    private val target: Any?,
    private val targetExclude: Any?,
    private val lineEndings: String?,
    private val encoding: Charset?
)

/** Stands in for a format's task. */
internal abstract class SpotlessTask : DefaultTask() {
    var stepsInternalRoundtrip = Roundtrip(emptyList())
}

internal class Roundtrip(
    val steps: List<Any>
)

/** Stands in for a step: it names files as files and as paths, as steps do. */
class Step(
    val name: String,
    private val files: List<File>,
    private val paths: List<String>
) : Serializable
