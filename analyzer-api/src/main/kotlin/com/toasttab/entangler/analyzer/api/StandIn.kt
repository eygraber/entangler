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

import java.nio.file.Path

/** Describes the Gradle tasks that run an analyzer and how fully the analyzer reproduces their results. */
interface StandIn {
    /**
     * What an agent is told the analyzer leaves to its tasks, as sentences that follow "One exception:", or null when it
     * leaves nothing.
     */
    val exception: String?
        get() = null

    /**
     * What an agent is told the analyzer reports besides what its tasks' names say, as a sentence, or null when that is
     * nothing.
     */
    val also: String?
        get() = null

    /** Whether the analyzer reproduces its tasks’ results in [project]. A task is covered only if every analyzer it runs does. */
    fun able(project: ProjectWiring): Boolean =
        true

    /** What the analyzer's tasks read that the analyzer here does not. */
    fun unread(reported: Reported): Unread =
        Unread.NOTHING

    /** The files that the entries on [line], a line of a baseline the analyzer reads, are about. */
    fun baselined(line: String): List<String> =
        emptyList()

    /** The variants the task named [task] of [project] runs the analyzer for. Empty for a task that names none. */
    fun variants(project: ProjectWiring, task: String): List<String> =
        emptyList()

    /**
     * Whether the analyzer's tasks in [project] also judge the projects it depends on, as part of itself. The analyzer here
     * judges a file as its own project's task does.
     */
    fun judgesDependencies(project: ProjectWiring): Boolean =
        false

    /**
     * The files under [root] that the analyzer's tasks may find something new in once [deleted] are gone, though nothing
     * changed them. All are relative to [root].
     */
    fun leftBehind(root: Path, deleted: List<String>): List<String> =
        emptyList()

    /** An analyzer that reproduces all its tasks’ results and leaves nothing to them. */
    object Whole : StandIn
}
