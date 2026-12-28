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
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.analyzer.api.strings
import kotlinx.serialization.json.JsonObject
import java.util.Base64

/** One step of a Spotless format, with the id its state has in the build's model. */
class SpotlessStep(
    val name: String,
    val state: String
)

/**
 * One Spotless format of a project.
 *
 * @property ending the line ending Spotless leaves in the format's files, by the name Spotless has for it
 * @property unable why the sync could not read the format's steps, or null when it read them
 * @property targets what the format reads before its exclusions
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
    fun covers(relPath: String): Boolean =
        targets.any { it.covers(relPath) } && excluded.none { it.covers(relPath) }
}

/**
 * Spotless as a project's build runs it.
 *
 * @property lib the jars of Spotless itself that the build loaded, as Gradle fetched them
 */
class SpotlessWiring(
    val lib: List<String>,
    val formats: List<SpotlessFormat>
) {
    fun formats(relPath: String): List<SpotlessFormat> =
        formats.filter { it.covers(relPath) }
}

/**
 * A Spotless step as a build configured it, written by the sync in a form any checkout of the repository can read.
 *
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

    override fun project(section: JsonObject, sharing: Sharing): SpotlessWiring =
        SpotlessWiring(
            lib = sharing.texts(section.strings("lib")),
            formats =
            section.list("formats").filterIsInstance<JsonObject>().map { format ->
                SpotlessFormat(
                    name = sharing.text(format.str("name").orEmpty()),
                    ending = sharing.text(format.str("ending").orEmpty()),
                    encoding = sharing.text(format.str("encoding").orEmpty()),
                    targets = sharing.trees(format, "targets"),
                    excluded = sharing.trees(format, "excluded"),
                    steps = format.list("steps").filterIsInstance<JsonObject>().map {
                        SpotlessStep(sharing.text(it.str("name").orEmpty()), sharing.text(it.str("state").orEmpty()))
                    },
                    unable = format.str("unable"),
                )
            },
        )

    override fun names(section: JsonObject): List<String> =
        section.list("formats").filterIsInstance<JsonObject>().flatMap { it.list("steps") }.filterIsInstance<JsonObject>()
            .mapNotNull { it.str("state") }

    override fun shared(entry: JsonObject): StepState =
        StepState(Base64.getDecoder().decode(entry.str("bytes").orEmpty()), entry.strings("local"), entry.strings("fetched"))
}
