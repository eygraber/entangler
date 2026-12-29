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

/**
 * What a sync reported of a checkout's builds.
 *
 * @property projects each project as last synced
 * @param shared what the projects' sections share, as their parsers read it, by the reader's id
 */
class Reported(
    val projects: Collection<ProjectWiring>,
    private val shared: Map<String, Collection<Any>>
) {
    /** What the sections of the reader [section] share. */
    fun shared(section: String): Collection<Any> =
        shared[section].orEmpty()
}

/**
 * What the Gradle tasks that run an analyzer read and the analyzer here does not.
 *
 * @property trees the files and trees its tasks read
 * @property unseen the trees its tasks read of which the analyzer here reads the files the worker takes for source, and no other
 * @property kind whether its tasks read a file for the kind of file it is
 */
class Unread(
    val trees: List<Tree> = emptyList(),
    val unseen: List<Tree> = emptyList(),
    @Suppress("NoDefaultOnInjected") val kind: (String) -> Boolean = { false }
) {
    companion object {
        /** The tasks read nothing the analyzer here does not. */
        val NOTHING = Unread()

        /** The files at [paths], whatever they are. */
        fun files(paths: Collection<String>): List<Tree> =
            paths.distinct().map { Tree(it, EVERYTHING) }

        private val EVERYTHING = Patterns(emptyList(), emptyList())
    }
}

/**
 * A tool as a project's build resolved it.
 *
 * @property name the tool's name in the model
 * @property version the version the build resolved, or null when the sync found none
 * @property jars the jars it runs from, as the sync reported them
 * @property unable why Gradle could not resolve them, or null when it did
 */
data class ResolvedTool(
    val name: String,
    val version: String?,
    val jars: List<String>,
    val unable: String?
)

/**
 * A version of something a build runs an analyzer with, which a version catalog pins when exactly one key that a library of
 * one of [groups], Maven groups and plugin ids, refers to has that version.
 *
 * @property name names what is versioned in a model
 * @property version the version the build runs
 */
data class Versioned(
    val name: String,
    val groups: List<String>,
    val version: String
)

/** What Gradle fetched as [file], under [name], or null when [file] is not in Gradle's cache of fetched modules. */
fun fetched(name: String, file: String): Versioned? =
    FETCHED.find(file)?.let { Versioned(name, listOf(it.groupValues[1]), it.groupValues[2]) }

/** The project directory a jar under a `build` directory is built from, or null for a coordinate. */
fun builtFrom(artifact: String): String? =
    artifact.takeIf { it.endsWith(".jar") && "/build/" in it }?.substringBefore("/build/")

/** What a build resolved for an analyzer to run with. */
interface Tooling {
    /** The tools [project]'s build resolved for the analyzer. */
    fun tools(project: ProjectWiring): List<ResolvedTool> =
        emptyList()

    /** The rule jars and the like that the builds name for the analyzer. */
    fun artifacts(reported: Reported): List<String> =
        emptyList()

    /** The versions the builds run the analyzer with. A model is for the versions a catalog pins of these. */
    fun versions(reported: Reported): List<Versioned> =
        emptyList()

    /** An analyzer for which a build resolves nothing. */
    object None : Tooling
}

private val FETCHED = Regex("/modules-2/files-2\\.1/([^/]+)/[^/]+/([^/]+)/[0-9a-f]+/[^/]+$")
