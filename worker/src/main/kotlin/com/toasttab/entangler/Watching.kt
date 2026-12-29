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

import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.isDirectory

/** Tells of changes to the entries of directories, so that what was read from them need not be read again to find out. */
internal interface Watching {
    /**
     * A watch that covers nothing yet.
     *
     * @param skip a directory under a tree that is left out with all it holds
     * @param changed called with an entry of a covered directory that was created, changed or deleted, or with null when
     * changes were lost and any entry may have changed. It is called on the watching thread and must not wait.
     */
    fun watch(skip: (Path) -> Boolean, changed: (Path?) -> Unit): Watch
}

/** The directories one reader has watched, until it is closed. */
internal interface Watch : AutoCloseable {
    /**
     * Has the watch cover [directories] themselves and every directory at or under [trees], and nothing it covered before
     * besides. A directory that appears under a tree is covered from then on. One that does not exist is left out, which the
     * watch of its parent tells of when it appears.
     *
     * @return whether every directory that exists is watched. When one is not, changes in it go untold.
     */
    fun cover(directories: Collection<Path>, trees: Collection<Path>): Boolean

    override fun close()
}

/** Whether [service] learns of changes from the platform, and does not read each registered directory again and again to find them. */
internal fun notified(service: WatchService): Boolean =
    !service.javaClass.simpleName.startsWith("Polling")

/** Watches nothing, for a reader that is to read again every time. */
internal object Unwatched : Watching {
    override fun watch(skip: (Path) -> Boolean, changed: (Path?) -> Unit): Watch =
        object : Watch {
            override fun cover(directories: Collection<Path>, trees: Collection<Path>): Boolean =
                false

            override fun close() =
                Unit
        }
}

/**
 * Watches directories through one [WatchService], on one thread. A directory several watches cover is registered once. Where
 * the platform has no file events the service polls, at an interval of its own.
 *
 * @param deep whether a tree is watched with every directory under it. A service that polls reads each registered directory
 * again and again, so it is given no trees, and [Watch.cover] then answers that not everything is watched.
 * @param onError told what could not be watched, and why
 */
internal class DirectoryWatcher(
    private val service: WatchService,
    private val deep: Boolean,
    private val onError: (String, Throwable) -> Unit
) : Watching,
    AutoCloseable {
    private inner class Covering(
        val skip: (Path) -> Boolean,
        val changed: (Path?) -> Unit
    ) : Watch {
        var trees: Set<Path> = emptySet()
        val covered = mutableSetOf<Path>()

        override fun cover(directories: Collection<Path>, trees: Collection<Path>): Boolean =
            synchronized(keys) {
                this.trees = trees.toSet()
                val wanted = directories.filterTo(mutableSetOf()) { it.isDirectory() }
                var whole = deep || trees.none { it.isDirectory() }
                if (deep) {
                    for (tree in trees) {
                        whole = under(tree, skip, wanted) && whole
                    }
                }
                (covered - wanted).forEach { release(this, it) }
                for (directory in wanted - covered) {
                    whole = register(this, directory) && whole
                }
                whole
            }

        override fun close() {
            synchronized(keys) {
                covered.toList().forEach { release(this, it) }
                trees = emptySet()
            }
        }
    }

    private val keys = HashMap<Path, WatchKey>()
    private val readers = HashMap<Path, MutableSet<Covering>>()
    private val registered = AtomicInteger()
    private val thread = Thread.ofVirtual().name("watch").start(::run)

    /** How many directories are registered. */
    val size: Int
        get() = registered.get()

    override fun watch(skip: (Path) -> Boolean, changed: (Path?) -> Unit): Watch =
        Covering(skip, changed)

    override fun close() {
        service.close()
        thread.join()
    }

    private fun run() {
        while (true) {
            val key =
                try {
                    service.take()
                } catch (_: ClosedWatchServiceException) {
                    return
                } catch (_: InterruptedException) {
                    return
                }
            val directory = key.watchable() as Path
            val events = key.pollEvents()
            val valid = key.reset()
            val told = mutableListOf<Pair<Covering, Path?>>()
            synchronized(keys) {
                val reading = readers[directory].orEmpty().toList()
                for (event in events) {
                    val entry = if (event.kind() == OVERFLOW) null else directory.resolve(event.context() as Path)
                    if (entry != null && event.kind() == ENTRY_CREATE) {
                        reading.forEach { appeared(it, entry) }
                    }
                    reading.forEach { told += it to entry }
                }
                if (!valid && keys[directory] === key) {
                    reading.forEach {
                        release(it, directory)
                        told += it to directory
                    }
                }
            }
            for ((reader, entry) in told) {
                try {
                    reader.changed(entry)
                } catch (failure: Exception) {
                    onError("watch of $directory", failure)
                }
            }
        }
    }

    /** Covers [entry] and what is under it for [reader] when it is a directory that appeared under one of the reader's trees. */
    private fun appeared(reader: Covering, entry: Path) {
        if (!deep || reader.trees.none { entry.startsWith(it) } || reader.skip(entry) || !entry.isDirectory()) {
            return
        }
        val found = mutableSetOf<Path>()
        under(entry, reader.skip, found)
        (found - reader.covered).forEach { register(reader, it) }
    }

    /** Adds [tree] and every directory under it that is not skipped to [found]. Returns whether all of it could be walked. */
    private fun under(tree: Path, skip: (Path) -> Boolean, found: MutableSet<Path>): Boolean {
        if (!tree.isDirectory()) {
            return true
        }
        var whole = true
        Files.walkFileTree(
            tree,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(directory: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (directory != tree && skip(directory)) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    found.add(directory)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, failure: IOException): FileVisitResult {
                    whole = false
                    return FileVisitResult.CONTINUE
                }
            }
        )
        return whole
    }

    private fun register(reader: Covering, directory: Path): Boolean {
        if (directory !in keys) {
            try {
                keys[directory] = directory.register(service, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
                registered.incrementAndGet()
            } catch (failure: IOException) {
                if (directory.isDirectory()) {
                    onError("watch of $directory", failure)
                    return false
                }
                return true
            }
        }
        readers.getOrPut(directory, ::mutableSetOf).add(reader)
        reader.covered.add(directory)
        return true
    }

    private fun release(reader: Covering, directory: Path) {
        reader.covered.remove(directory)
        val left = readers[directory] ?: return
        left.remove(reader)
        if (left.isEmpty()) {
            readers.remove(directory)
            keys.remove(directory)?.cancel()
            registered.decrementAndGet()
        }
    }
}
