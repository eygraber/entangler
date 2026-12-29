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

package com.toasttab.entangler.analyzer.api

import kotlinx.serialization.json.JsonObject

/**
 * Reads what an analyzer's reader in the sync reported. An [AnalyzerProvider] names its module's parsers, and what they
 * return is kept with the synced model, read once.
 */
@Suppress("NoRawJson")
interface SectionParser {
    /** The id of the sync reader whose sections this reads. */
    val id: String

    /**
     * A project's section as the analyzer keeps it, which [ProjectWiring.section] then returns. The worker cannot know the
     * section's shape, so the analyzer reads it into a class of its own with [reported].
     */
    fun project(section: JsonObject, sharing: Sharing): Any

    /** The ids of what [section] shares with other projects' sections. What no stored project names is dropped. */
    fun names(section: JsonObject): List<String> =
        emptyList()

    /** One thing the sections share, as the analyzer keeps it, which [Synced.shared] then returns. */
    fun shared(entry: JsonObject): Any =
        entry
}

/** Gives the parsers of one build's model the same object for equal values, which the projects of a build mostly report. */
interface Sharing {
    /** One string for every [text] that is equal to it. */
    fun text(text: String): String

    /** One list for equal [texts], of strings shared as [text] shares them. */
    fun texts(texts: List<String>): List<String>

    /** One list for the projects that report the same jars. */
    fun jars(paths: List<String>): List<String>

    /** The trees a sync [reported]. */
    fun trees(reported: List<TreeReport>): List<Tree>

    /** One object for equal [includes] and [excludes]. */
    fun patterns(includes: List<String>, excludes: List<String>): Patterns

    /** The first value equal to [value] that was given, as [finish] made it. */
    fun <T : Any> same(value: T, finish: (T) -> T): T
}
