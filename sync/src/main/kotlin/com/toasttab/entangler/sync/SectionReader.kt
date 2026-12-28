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
    /** The key the project's part of the model holds the section under. */
    val id: String

    /**
     * What the names of the types of the tasks its plugin registers start with. The sync creates none of those tasks to see
     * what they depend on: they do the build's work.
     */
    val owns: List<String>
        get() = emptyList()

    /**
     * What the project of [reader] wires for the analyzer, or null when it wires nothing. Notes in [ProjectReader.analysis]
     * each task that runs the analyzer and nothing else.
     */
    fun read(reader: ProjectReader): Section?
}

/** One analyzer's part of what a project reports. */
interface Section {
    /** What the model holds, as JSON by an id the section's entry names, of what many projects of a build report alike. */
    val shared: Map<String, String>
        get() = emptyMap()

    /** What the model holds for the project, once [graph] says which tasks lead to the analyzers. */
    fun entry(graph: TaskGraph): Entry
}

/** A section that is [entry] whatever the tasks lead to. */
fun section(entry: Entry): Section =
    object : Section {
        override fun entry(graph: TaskGraph): Entry =
            entry
    }
