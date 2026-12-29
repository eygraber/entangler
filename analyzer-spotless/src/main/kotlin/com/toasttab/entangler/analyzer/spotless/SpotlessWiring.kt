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

package com.toasttab.entangler.analyzer.spotless

import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.TreeReport
import com.toasttab.entangler.analyzer.api.reported
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.Base64

/** One step of a Spotless format: its [name], and the id its [state] has in the build's model. */
class SpotlessStep(
    val name: String,
    val state: String
)

/**
 * One Spotless format of a project.
 *
 * @property name the format's name in the build
 * @property ending the line ending Spotless leaves in the format's files, by the name Spotless has for it
 * @property encoding the character set Spotless reads and writes the format's files in, by its name
 * @property targets what the format reads before its exclusions
 * @property steps the format's steps, in the order Spotless runs them
 * @property unable why the sync could not read the format's steps, or null when it read them
 */
class SpotlessFormat(
    val name: String,
    val ending: String,
    val encoding: String,
    val targets: List<Tree>,
    private val excluded: List<Tree>,
    val steps: List<SpotlessStep>,
    val unable: String?,
) {
    /** Whether the format reads the file at [relPath]. */
    fun covers(relPath: String): Boolean =
        targets.any { it.covers(relPath) } && excluded.none { it.covers(relPath) }
}

/**
 * Spotless as a project's build runs it.
 *
 * @property lib the jars of Spotless itself that the build loaded, as Gradle fetched them
 * @property formats the project's formats
 */
class SpotlessWiring(
    val lib: List<String>,
    val formats: List<SpotlessFormat>
) {
    /** The formats that read the file at [relPath]. */
    fun formats(relPath: String): List<SpotlessFormat> =
        formats.filter { it.covers(relPath) }
}

/**
 * A Spotless step as a build configured it, written by the sync in a form any checkout of the repository can read.
 *
 * @property bytes the step as the sync wrote it
 * @property local the files inside the checkout that the step names, relative to the checkout
 * @property fetched the files outside the checkout that the step names, which Gradle fetched
 */
class StepState(
    val bytes: ByteArray,
    val local: List<String>,
    val fetched: List<String>
)

/** The project's Spotless as it reported it, or null for a project without the plugin. */
internal val ProjectWiring.spotless: SpotlessWiring?
    get() = section(SpotlessSections.id) as SpotlessWiring?

/** The Spotless step a format names as [id]. */
internal fun Synced.state(id: String): StepState? =
    shared(SpotlessSections.id, id) as StepState?

/** The Spotless steps the projects name. */
internal val Reported.states: List<StepState>
    get() = shared(SpotlessSections.id).filterIsInstance<StepState>()

/** Reads the Spotless a project reported, and the steps its formats name. */
internal object SpotlessSections : SectionParser {
    override val id: String = "spotless"

    override fun project(section: JsonObject, sharing: Sharing): SpotlessWiring {
        val report = section.reported<SpotlessReport>()
        return SpotlessWiring(
            lib = sharing.texts(report.lib),
            formats =
            report.formats.map { format ->
                SpotlessFormat(
                    name = sharing.text(format.name),
                    ending = sharing.text(format.ending),
                    encoding = sharing.text(format.encoding),
                    targets = sharing.trees(format.targets),
                    excluded = sharing.trees(format.excluded),
                    steps = format.steps.map { SpotlessStep(sharing.text(it.name), sharing.text(it.state.orEmpty())) },
                    unable = format.unable,
                )
            },
        )
    }

    override fun names(section: JsonObject): List<String> =
        section.reported<SpotlessReport>().formats.flatMap { it.steps }.mapNotNull { it.state }

    override fun shared(entry: JsonObject): StepState {
        val report = entry.reported<StepStateReport>()
        return StepState(Base64.getDecoder().decode(report.bytes), report.local, report.fetched)
    }
}

@Serializable
private class SpotlessReport @SkippedByGeneratedSerializer constructor() {
    val lib: List<String> = emptyList()
    val formats: List<FormatReport> = emptyList()
}

@Serializable
private class FormatReport @SkippedByGeneratedSerializer constructor() {
    val name: String = ""
    val ending: String = ""
    val encoding: String = ""
    val targets: List<TreeReport> = emptyList()
    val excluded: List<TreeReport> = emptyList()
    val steps: List<StepReport> = emptyList()
    val unable: String? = null
}

@Serializable
private class StepReport @SkippedByGeneratedSerializer constructor() {
    val name: String = ""
    val state: String? = null
}

/** A step's state as a sync reports it: its serialized bytes in Base64, and the jars it loads. */
@Serializable
private class StepStateReport @SkippedByGeneratedSerializer constructor() {
    val bytes: String = ""
    val local: List<String> = emptyList()
    val fetched: List<String> = emptyList()
}
