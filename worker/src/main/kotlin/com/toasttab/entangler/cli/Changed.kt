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

package com.toasttab.entangler.cli

import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.isSource
import com.toasttab.entangler.workspace.readBranchChanges
import com.toasttab.entangler.workspace.readSource
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * The files under a directory that its checkout's branch changes, of whatever kind. Which of them an analyzer covers is for
 * the analyzers to say.
 *
 * @property files the ones that exist
 * @property gap why [files] may not be all of them, or null when they are
 */
internal class Changed(
    val files: List<Path>,
    val gap: String?
)

/** What the branch of the checkout that holds [directory] changes under it, or null when it is in no checkout or git cannot say. */
internal fun Worktrees.changedUnder(directory: Path): Changed? {
    val root = at(directory)?.root ?: return null
    val tree = readTreeState(root) ?: return null
    val branch = readBranchChanges(root, tree)
    val gap =
        when {
            !tree.whole -> "git lists only some of the new files here, so not every file the branch changes was read"
            branch == null -> "git names no default branch of origin to compare with, so only uncommitted changes were read"
            else -> null
        }
    val within = directory.toRealPath()
    val files =
        (branch?.files ?: tree.present)
            .map(root::resolve)
            .filter { (it.startsWith(within) || it.startsWith(directory)) && it.exists() }
    return Changed(files, gap)
}

/**
 * What the file at [file] holds, or null when it cannot be read. One that the branch changes under a directory, which is not
 * [named], is read like one a shell command changed: a file of a kind that is not source is left alone when it holds more than
 * an analyzer is given.
 */
internal fun readChanged(file: Path, relPath: String, named: Boolean): String? =
    if (named || isSource(relPath)) runCatching { file.readText() }.getOrNull() else readSource(file)
