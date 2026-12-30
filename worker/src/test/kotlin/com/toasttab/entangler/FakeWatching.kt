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

import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** A watcher that sends test-specified changes to watches covering their locations. */
internal class FakeWatching : Watching {
    class Covered(
        val skip: (Path) -> Boolean,
        val changed: (Path?) -> Unit
    ) : Watch {
        @Volatile
        var directories: Set<Path> = emptySet()

        @Volatile
        var trees: Set<Path> = emptySet()

        override fun cover(directories: Collection<Path>, trees: Collection<Path>): Boolean {
            this.directories = directories.toSet()
            this.trees = trees.toSet()
            return true
        }

        override fun close() {
            directories = emptySet()
            trees = emptySet()
        }

        fun covers(directory: Path): Boolean =
            directory in directories ||
                trees.any { tree -> directory.startsWith(tree) && generateSequence(directory) { it.parent }.takeWhile { it != tree }.none(skip) }
    }

    val watches = CopyOnWriteArrayList<Covered>()

    override fun watch(skip: (Path) -> Boolean, changed: (Path?) -> Unit): Watch =
        Covered(skip, changed).also { watches += it }

    /** Notifies watches covering [entry]'s directory of its creation, change or deletion. Returns the number notified. */
    fun change(entry: Path): Int {
        val told = watches.filter { it.covers(entry.parent) }
        told.forEach { it.changed(entry) }
        return told.size
    }

    /** Notifies every watch with coverage that changes were lost. */
    fun overflow() {
        watches.filter { it.directories.isNotEmpty() || it.trees.isNotEmpty() }.forEach { it.changed(null) }
    }
}
