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

import com.toasttab.entangler.MICROS_PER_MILLI
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.log.CheckTimings
import com.toasttab.entangler.log.TimedAnalysis
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.toMicros
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.isSource
import com.toasttab.entangler.workspace.readBranchChanges
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Path
import java.time.Duration
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText

/** Runs every analyzer on a file for whoever asks: the `check` command prints what they find, and a benchmark reads the timings. */
internal class Check(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val scheduler: Scheduler,
) {
    /**
     * Prints what each analyzer finds in [file], once a sync under way of the build it is in has ended. A directory stands for
     * the source files under it that its checkout's branch changes. A path that names nothing gets one line that says so.
     */
    fun print(file: Path): String {
        if (!file.exists()) {
            return "$file: no such file\n"
        }
        if (file.isDirectory()) {
            val changed = changed(file) ?: return outside(file)
            return changed.joinToString("") { print(it) }.ifEmpty { "$file: the branch changes no source file here\n" }
        }
        val (worktree, relPath) = worktrees.find(file) ?: return outside(file)
        val content = runCatching { file.readText() }.getOrElse { return "$file: unreadable\n" }
        wirings.need(worktree, relPath)
        wirings.settle(worktree, relPath, LIMIT)
        val analyses = scheduler.submit(Target(worktree, relPath, content))
        return buildString {
            append(relPath).append('\n')
            for ((analyzer, future) in analyses) {
                val analysis = future.get(LIMIT.toMinutes(), TimeUnit.MINUTES)
                val verdict = analysis.verdict
                val source = if (analysis.cached) "cached" else "%.1f ms".format(Locale.ROOT, analysis.took.toMicros() / MICROS_PER_MILLI)
                append("  %-10s %-9s %-9s %s\n".format(analyzer, verdict.outcome, source, verdict.note.orEmpty()))
                verdict.findings.forEach { append("    ${it.line}:${it.column} ${it.rule}: ${it.message.take(240)}\n") }
            }
        }
    }

    /** The source files under [directory] that its checkout's branch changes, or null when git cannot say. */
    private fun changed(directory: Path): List<Path>? {
        val root = worktrees.at(directory)?.root ?: return null
        val tree = readTreeState(root) ?: return null
        val files = readBranchChanges(root, tree)?.files ?: tree.present
        val within = directory.toRealPath()
        return files.filter(::isSource).map(root::resolve).filter { it.startsWith(within) || it.startsWith(directory) }
    }

    /**
     * Analyzes [content] as the file at [path] and reports what each analyzer found and where the time went: `runMicros` inside
     * the analyzer and `totalMicros` from the request to its result.
     */
    fun timings(path: String, content: String): String {
        val (worktree, relPath) =
            worktrees.find(Path.of(path))
                ?: return CheckTimings(error = outside(Path.of(path)).trim()).print()
        val start = monotonic()
        val analyses = scheduler.submit(Target(worktree, relPath, content))
        val finished = ConcurrentHashMap<String, Duration>()
        analyses.forEach { (analyzer, future) -> future.whenComplete { _, _ -> finished[analyzer] = monotonic() } }
        val timed =
            analyses.map { (analyzer, future) ->
                val analysis = future.get(LIMIT.toMinutes(), TimeUnit.MINUTES)
                TimedAnalysis(
                    analyzer = analyzer,
                    outcome = analysis.verdict.outcome.name,
                    cached = analysis.cached,
                    runMicros = analysis.took.toMicros(),
                    totalMicros = ((finished[analyzer] ?: monotonic()) - start).toMicros(),
                    note = analysis.verdict.note,
                    found = analysis.verdict.findings.map { "${it.line}:${it.column} ${it.rule} ${it.message}" },
                )
            }
        return CheckTimings(timed).print()
    }
}

private val LIMIT = Duration.ofMinutes(5)
