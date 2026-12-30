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

import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.isSource
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The `format` command.
 *
 * @param formatters what each formatter makes of a file, in the order they are tried
 */
internal class Format(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val formatters: List<(Target) -> Formatting>,
) {
    /**
     * Rewrites each of [paths] as the repository's formatter would, when that changes it, says what the formatter reports and
     * cannot correct, and last prints a line that says how the formatting ended and counts the files, the ones rewritten, the
     * ones left with something formatting cannot correct and the ones a formatter could not work on. A directory stands for the
     * files under it that its checkout's branch changes and a formatter covers: the others are neither printed nor counted.
     */
    fun rewrite(paths: List<Path>): String {
        val tally = Formatted()
        val printed = paths.joinToString("") { rewrite(it, tally) }
        return printed + tally.line()
    }

    private fun rewrite(path: Path, tally: Formatted): String {
        if (!path.isDirectory()) {
            return format(path, tally, named = true).orEmpty()
        }
        val changed = worktrees.changedUnder(path) ?: return tally.unreached(outside(path))
        val gap = changed.gap?.let { tally.unreached("$path: $it\n") }.orEmpty()
        val covered = changed.files.mapNotNull { format(it, tally, named = false) }
        if (covered.isEmpty()) {
            return gap.ifEmpty { "$path: the branch changes no file here that a formatter covers\n" }
        }
        return gap + covered.joinToString("")
    }

    /**
     * What came of formatting [file]. Of a file that is not [named] but changed under a directory that is, null when no
     * formatter covers it.
     */
    private fun format(file: Path, tally: Formatted, named: Boolean): String? {
        if (!tally.seen.add(file)) {
            return ""
        }
        val found = worktrees.find(file)
        val content = found?.let { readChanged(file, it.second, named) }
        if (found == null || content == null) {
            return if (named) tally.unreached(if (found == null) outside(file) else "$file: unreadable\n") else null
        }
        val (worktree, relPath) = found
        tally.files++
        if (named || isSource(relPath) || wirings.outdated(worktree, relPath).isNotEmpty()) {
            wirings.need(worktree, relPath)
        }
        val target = Target(worktree, relPath, content)
        val done =
            when (
                val result =
                    runCatching { formatters.firstNotNullOfOrNull { format -> format(target).takeIf { it != Formatting.NotCovered } } }
                        .getOrElse { return tally.unable("$relPath: ${it.toString().take(240)}\n") }
            ) {
                null, Formatting.NotCovered -> return tally.uncovered("$relPath: no formatter of the build covers this file\n", named)
                is Formatting.Unable -> return tally.unable("$relPath: ${result.reason}\n")
                is Formatting.Done -> result
            }
        val changed = done.content != content
        if (changed) {
            if (runCatching { file.readText() }.getOrNull() != content) {
                return tally.unable("$relPath: changed while it was being formatted, so it was left as it is. Run the command again.\n")
            }
            file.writeText(done.content)
            tally.rewritten++
        }
        if (done.uncorrected.isNotEmpty()) {
            tally.uncorrected++
            val did = if (changed) "formatted, but" else "left as it is, because"
            return "$relPath: $did formatting cannot correct:\n" + done.uncorrectedLines().joinToString("") { "  $it\n" }
        }
        return if (changed) "$relPath: formatted\n" else "$relPath: already formatted\n"
    }
}

/** What a run of the `format` command has come to so far. */
private class Formatted {
    val seen = mutableSetOf<Path>()
    var files = 0
    var rewritten = 0
    var uncorrected = 0
    private var unable = 0
    private var unreached = 0

    /** What is printed of a file no formatter covers: [said] when it was [named], and nothing, without counting it, when not. */
    fun uncovered(said: String, named: Boolean): String? {
        if (!named) {
            files--
        }
        return said.takeIf { named }
    }

    /** Counts a file a formatter could not work on, of which [said] is what is printed. */
    fun unable(said: String): String {
        unable++
        return said
    }

    /** Counts a path that could not be formatted, of which [said] is what is printed. */
    fun unreached(said: String): String {
        unreached++
        return said
    }

    fun line(): String {
        val ending =
            when {
                unreached > 0 -> Ending.FAILED
                uncorrected > 0 -> Ending.FOUND
                unable > 0 -> Ending.INCOMPLETE
                else -> Ending.PASSED
            }
        val counts =
            listOfNotNull(
                counted(files, "file"),
                "$rewritten rewritten",
                "$uncorrected with problems left",
                "$unable not formatted",
                "${counted(unreached, "path")} not reached".takeIf { unreached > 0 },
            )
        return ending("format", ending, counts)
    }
}
