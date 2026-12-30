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

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/**
 * What the class directories among a classpath's entries held when they were listed. A compiler session reads a class directory
 * once and keeps what it read, so one built from these directories is right only while they hold the same files.
 */
data class ClassListing(
    private val directories: List<ListedDirectory>
) {
    /** Names every file under the directories by its path, size and modification time. */
    val contents: String = directories.joinToString("|") { it.contents }

    /**
     * Whether the directories hold now what they held when they were listed, read from disk at each call. A file added,
     * removed or renamed says they do not, as does a Kotlin module marker written again, which the Kotlin compiler does each
     * time it compiles into a directory. Any other file written again in place says so only when something had been written
     * to the directories in the two seconds before they were listed: otherwise the next listing names that file anew.
     */
    fun current(): Boolean =
        directories.all { it.current() }

    /** This listing with the directories of [other]. */
    operator fun plus(other: ClassListing): ClassListing =
        ClassListing(directories + other.directories)

    companion object {
        /** Lists the class directories among [entries] as they are at [now]. Jars are not read. */
        fun of(entries: List<Path>, now: Instant): ClassListing =
            ClassListing(entries.filter { !it.toString().endsWith(JAR) }.map { listed(it, now) })
    }
}

/**
 * One class directory as it was listed.
 *
 * @property root the classpath entry, a directory or nothing yet
 * @property contents names every file under [root] by its path, size and modification time
 * @param written when [root], each directory under it and each of its Kotlin module markers was last written, in
 * nanoseconds of the epoch, or -1 for a [root] that is no directory. A directory's time changes when an entry is added to it,
 * removed or renamed
 * @param settled whether each of those times was more than two seconds before the listing. More may be written within the
 * same step of the file system's clock to what was only just written, which leaves its time as it was
 */
data class ListedDirectory(
    val root: Path,
    val contents: String,
    private val written: Map<Path, Long>,
    private val settled: Boolean
) {
    internal fun current(): Boolean =
        if (settled) written.all { (file, time) -> writtenAt(file, file == root) == time } else Listing(root).read() == contents
}

private class Listing(
    val root: Path
) {
    val written = mutableMapOf<Path, Long>()
    private val digest = MessageDigest.getInstance("SHA-256")

    /** Names every file under [root], and notes in [written] when it, its directories and its module markers were written. */
    fun read(): String {
        val time = writtenAt(root, true)
        written[root] = time
        if (time != MISSING) {
            digest.update("$root\n".toByteArray())
            list(root, markers = false)
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun list(directory: Path, markers: Boolean) {
        val names =
            try {
                Files.newDirectoryStream(directory).use { entries -> entries.map { it.fileName.toString() }.sorted() }
            } catch (_: IOException) {
                digest.update(UNREAD)
                return
            }
        for (name in names) {
            val file = directory.resolve(name)
            val facts = attributes(file, false)
            val time = facts?.lastModifiedTime()?.to(TimeUnit.NANOSECONDS) ?: MISSING
            when {
                facts == null -> digest.update("$name\n".toByteArray())

                facts.isDirectory -> {
                    digest.update("$name/\n".toByteArray())
                    written[file] = time
                    list(file, markers = directory == root && name == META_INF)
                }

                else -> {
                    digest.update("$name\u0000$time\u0000${facts.size()}\n".toByteArray())
                    if (markers && name.endsWith(MODULE_MARKER)) {
                        written[file] = time
                    }
                }
            }
        }
        digest.update(END)
    }
}

private fun listed(root: Path, now: Instant): ListedDirectory {
    val listing = Listing(root)
    val contents = listing.read()
    val settled = now.minus(SETTLED).let { TimeUnit.SECONDS.toNanos(it.epochSecond) + it.nano }
    return ListedDirectory(root, contents, listing.written, listing.written.values.all { it < settled })
}

/**
 * When [file] was last written, in nanoseconds of the epoch. [MISSING] for one that cannot be read, and for a [root] that is no
 * directory, which is read through a link where anything under it is not.
 */
private fun writtenAt(file: Path, root: Boolean): Long =
    attributes(file, root)?.takeIf { !root || it.isDirectory }?.lastModifiedTime()?.to(TimeUnit.NANOSECONDS) ?: MISSING

private fun attributes(file: Path, followed: Boolean): BasicFileAttributes? =
    try {
        if (followed) {
            Files.readAttributes(file, BasicFileAttributes::class.java)
        } else {
            Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }
    } catch (_: IOException) {
        null
    }

/** How long before a listing a directory must have been written for its time to say that nothing was added to it since. */
private val SETTLED = Duration.ofSeconds(2)

private const val MISSING = -1L
private const val JAR = ".jar"
private const val META_INF = "META-INF"
private const val MODULE_MARKER = ".kotlin_module"
private val UNREAD = "?\n".toByteArray()
private val END = "\u0000\n".toByteArray()
