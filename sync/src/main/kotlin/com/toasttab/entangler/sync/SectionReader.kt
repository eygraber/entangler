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

package com.toasttab.entangler.sync

/**
 * Reads how a Gradle project wires one analyzer. An implementation is named in `META-INF/services` of a jar on the sync's
 * classpath and runs inside the build being synced, so it can use the Gradle API, this package and nothing else.
 */
interface SectionReader {
    /** The section's key in the project model. */
    val id: String

    /**
     * The prefixes of task type names registered by the plugin. The sync does not create these tasks to inspect their
     * dependencies because they perform build work.
     */
    val owns: List<String>
        get() = emptyList()

    /**
     * The analyzer wiring for [reader]'s project, or null when none exists. Records each task that only runs the analyzer
     * in [ProjectReader.analysis].
     */
    fun read(reader: ProjectReader): Section?
}

/** One analyzer's part of what a project reports. */
interface Section {
    /** What the model holds, as JSON by an id the section's entry names, of what many projects of a build report alike. */
    val shared: Map<String, String>
        get() = emptyMap()

    /** The project's model entry after [graph] identifies which tasks lead to analyzers. */
    fun entry(graph: TaskGraph): Entry
}

/** A section with a fixed [entry], independent of task dependencies. */
fun section(entry: Entry): Section =
    object : Section {
        override fun entry(graph: TaskGraph): Entry =
            entry
    }
