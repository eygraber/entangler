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

package com.toasttab.entangler

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Deletes what nothing owns any more in the scratch directory [scratch]: each entry in which nothing was written for [age],
 * such as a profiler recording or what a sync that was ended left behind. The entries named [owned] belong to the running
 * worker, which clears them itself. Returns what was deleted.
 */
@OptIn(ExperimentalPathApi::class)
internal fun sweep(scratch: Path, owned: Set<String>, age: Duration, clock: InstantSource): List<Path> {
    val before = clock.instant() - age
    val stale =
        runCatching { scratch.listDirectoryEntries() }
            .getOrDefault(emptyList())
            .filter { it.name !in owned && newest(it)?.isBefore(before) == true }
    return stale.filter { entry -> runCatching { entry.deleteRecursively() }.isSuccess }
}

/** The file in a repository's directory of stored models that holds the path of the repository's main checkout. */
internal const val CHECKOUT = ".checkout"

/**
 * Deletes the stored models of the repositories under [models] that nothing uses any more: each directory whose [CHECKOUT]
 * names a checkout that is gone, and each in which nothing was written for [age]. A worker writes that file when it reads a
 * repository's models, so the models of a repository in use are kept however long ago it was synced. Returns what was deleted.
 */
@OptIn(ExperimentalPathApi::class)
internal fun sweepModels(models: Path, age: Duration, clock: InstantSource): List<Path> {
    val before = clock.instant() - age
    val unused =
        runCatching { models.listDirectoryEntries() }
            .getOrDefault(emptyList())
            .filter { gone(it) || newest(it)?.isBefore(before) == true }
    return unused.filter { entry -> runCatching { entry.deleteRecursively() }.isSuccess }
}

/** Whether the repository directory [entry] names a checkout that no longer exists. */
private fun gone(entry: Path): Boolean {
    val named = runCatching { entry.resolve(CHECKOUT).readText().trim() }.getOrNull()
    return !named.isNullOrEmpty() && !Path.of(named).exists()
}

/** When [entry] or anything under it was last written, or null when that cannot be read. */
private fun newest(entry: Path): Instant? =
    runCatching { Files.walk(entry).use { walked -> walked.map { Files.getLastModifiedTime(it).toInstant() }.toList() }.maxOrNull() }.getOrNull()
