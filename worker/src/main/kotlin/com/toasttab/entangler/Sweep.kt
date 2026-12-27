package com.toasttab.entangler

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * Deletes what nothing owns any more in the scratch directory [scratch]: each entry in which nothing was written for [age],
 * such as a profiler recording or what a sync that was ended left behind. The entries named [owned] belong to the running
 * worker, which clears them itself. Returns what was deleted.
 */
@OptIn(ExperimentalPathApi::class)
internal fun sweep(scratch: Path, owned: Set<String>, age: Duration, clock: InstantSource): List<Path> {
    val before = clock.instant() - age
    val stale =
        runCatching { scratch.listDirectoryEntries() }.getOrDefault(emptyList())
            .filter { it.name !in owned && newest(it)?.isBefore(before) == true }
    return stale.filter { entry -> runCatching { entry.deleteRecursively() }.isSuccess }
}

/** When [entry] or anything under it was last written, or null when that cannot be read. */
private fun newest(entry: Path): Instant? =
    runCatching { Files.walk(entry).use { walked -> walked.map { Files.getLastModifiedTime(it).toInstant() }.toList() }.maxOrNull() }.getOrNull()
