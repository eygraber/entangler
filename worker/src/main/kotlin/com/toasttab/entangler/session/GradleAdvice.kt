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

package com.toasttab.entangler.session

import com.toasttab.entangler.Roster
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Stats
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.log.TasksAsked
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.workspace.BranchChanges
import com.toasttab.entangler.workspace.TaskTable
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.isSource
import com.toasttab.entangler.workspace.operationUnderWay
import com.toasttab.entangler.workspace.readBaselineChanges
import com.toasttab.entangler.workspace.readBranchChanges
import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readDeleted
import com.toasttab.entangler.workspace.readSource
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * What the agent is told about a shell command that asks Gradle for tasks the analyzers repeat. The command runs as it is.
 *
 * @property note what to say, or null when there is nothing to say
 * @property told the findings [note] lists
 * @property record what the event log keeps of it
 */
internal class Advice(
    val note: String?,
    val told: List<Told>,
    val record: TasksAsked
)

/** Answers a shell command that asks Gradle for tasks that do nothing but repeat analyzers with what those analyzers find. */
internal class GradleAdvice(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val scheduler: Scheduler,
    private val roster: Roster,
    private val settings: Settings,
    private val stats: Stats,
    private val wording: Wording,
) {
    /**
     * What the analyzers behind some Gradle tasks say about the files a branch changes.
     *
     * @property why the reason the analyzers could not say, when [findings] is null
     * @property files how many source files the branch changes
     * @property findings what the branch introduces, or null when the analyzers could not say
     * @property older how many findings the analyzers report in those files that the branch did not introduce
     * @property answered the tasks [findings] answer for, which leaves out any whose analyzers could not say
     * @property syncing the sync whose end the analyzers wait on, when that is why they could not say
     */
    private class Review(
        val why: String,
        val files: Int,
        val findings: List<Told>?,
        val older: Int,
        val answered: List<String>,
        val syncing: Wirings.Syncing? = null
    )

    /**
     * What to tell the agent about the Gradle tasks [event]'s shell command asks for that repeat the analyzers: that they found
     * nothing in what the branch changes, so the tasks were not needed, or what they found, each finding once.
     *
     * @return null when the command asks for no such task, or it or a script it runs is in more than one checkout or in none
     */
    fun advise(session: Session, event: Event): Advice? {
        val command = event.command.orEmpty()
        val asked = runCatching { gradleAsked(command, event.cwd, ::script) }.getOrNull()?.takeIf { it.tasks.isNotEmpty() } ?: return null
        val worktree = event.cwd?.let { worktrees.ranIn(command, it) } ?: return null
        if (asked.scripts.any { worktrees.ranIn(it.text, it.directory) != worktree }) {
            return null
        }
        val table = wirings.of(worktree).tasks
        val covered = asked.tasks.distinct().filter { it in table.covered }.associateWith(table.covered::getValue).ifEmpty { return null }
        val review = review(session, worktree, table, covered, asked.paths)
        val findings = review.findings
        val verdict =
            when {
                findings == null -> "not checked, ${review.why}"
                findings.isNotEmpty() -> "problems found"
                review.older > 0 -> "only problems the branch did not introduce"
                else -> "nothing found"
            }
        val record =
            TasksAsked(covered.keys.joinToString(" "), verdict, review.answered.joinToString(" "), review.files, findings?.size ?: 0)
        stats.record("gradle tasks|${verdict.substringBefore(',')}", 1)
        if (findings == null && review.syncing != null) {
            return Advice(wording.syncing(covered.keys.toList(), review.syncing, worktree.root), emptyList(), record)
        }
        if (findings == null || (findings.isEmpty() && review.older > 0)) {
            return Advice(null, emptyList(), record)
        }
        if (findings.isEmpty()) {
            return Advice(wording.notNeeded(review.answered, review.files), emptyList(), record)
        }
        val untold = findings.distinct().filterNot { "${it.relPath}|${it.finding}" in session.reviewed }
        val shown = untold.take(MAX_TOLD)
        session.reviewed += shown.map { "${it.relPath}|${it.finding}" }
        return Advice(wording.found(review.answered, shown, untold.size - shown.size).takeIf { shown.isNotEmpty() }, shown, record)
    }

    /** What the script at [file] holds, for a command that runs it, or null when it is no file or holds more than a script that is read does. */
    private fun script(file: Path): String? =
        runCatching { file.takeIf { Files.isRegularFile(it) && Files.size(it) <= MAX_SCRIPT_BYTES }?.readText() }.getOrNull()

    /**
     * Runs the analyzers behind [covered], Gradle tasks with the analyzers each runs, on the source files the branch changes. A
     * task is left out of the answer when the branch changes something it reads and its analyzers do not, when the branch changes
     * more files than its analyzers are asked to take at once, when it is the task of a project among [paths], the tasks as the
     * command names them, that also judges the files the branch changes in the projects it depends on, or when one of its
     * analyzers could not check a file. The compiler errors
     * type resolution vouches for are findings of the tasks that run it, which a build would fail on too. An analyzer is also
     * run on what it says a deleted file leaves behind, where everything it finds counts as the branch's.
     * Nothing is answered when not every changed file is known, a source file cannot be read, or one's build is not synced as
     * the checkout is now.
     */
    private fun review(session: Session, worktree: Worktree, table: TaskTable, covered: Map<String, Set<String>>, paths: List<String>,): Review {
        val root = worktree.root
        if (operationUnderWay(root)) {
            return unchecked("a merge or rebase is unfinished", 0)
        }
        val tree = readTreeState(root)?.takeIf { it.whole } ?: return unchecked("git could not report on the checkout", 0)
        val changes = readBranchChanges(root, tree) ?: return unchecked("the branch has no base to compare with", 0)
        val sources = changes.files.filter { isSource(it) && worktrees.find(root.resolve(it)) != null }
        wirings.prefer(worktree, covered, sources)
        val deleted = readDeleted(root, changes.base).orEmpty()
        val read = changes.files - settled(root, changes, deleted).toSet()
        val unable =
            covered.mapValues { (task, analyzers) ->
                val alsoRead = table.alsoReads(analyzers, read)
                val limit = if (analyzers.any(roster::compiles)) MAX_REVIEWED_COMPILING else MAX_REVIEWED
                val beyond =
                    analyzers.firstNotNullOfOrNull { analyzer ->
                        table.judgedBeyond(analyzer, task, paths, sources)?.let {
                            analyzer to
                                it
                        }
                    }
                when {
                    alsoRead != null -> "the branch changes $alsoRead"
                    sources.size > limit -> "the branch changes ${sources.size} source files"
                    beyond != null -> "the ${beyond.first} of ${beyond.second} also judges the projects it depends on, which the branch changes"
                    else -> null
                }
            }
        val able = covered.filterKeys { unable[it] == null }
        if (able.isEmpty()) {
            return unchecked(unable.values.firstNotNullOf { it }, sources.size)
        }
        val asked = able.values.flatten().distinct()
        val started = roster.grounded(asked)
        val before =
            readCommitted(root, changes.base, sources) ?: return unchecked("git could not read the commit the branch started from", sources.size)
        val wiring = wirings.of(worktree)
        val unsynced = sources.filter { wirings.outdated(worktree, it).isNotEmpty() }
        if (unsynced.isNotEmpty()) {
            unsynced.forEach { wirings.need(worktree, it) }
            unsynced.firstNotNullOfOrNull { wirings.syncing(worktree, it) }?.let { syncing ->
                return Review(NOT_SYNCED, sources.size, null, 0, emptyList(), syncing)
            }
            return unchecked(NOT_SYNCED, sources.size)
        }
        val changed =
            sources.map { relPath ->
                val content = readSource(root.resolve(relPath)) ?: return unchecked("$relPath could not be read", sources.size)
                val then =
                    before[relPath]?.let {
                        Snapshot(it, wiring, scheduler.submit(Target(worktree, relPath, it), started, session.id), roster)
                    }
                Triple(
                    relPath,
                    Snapshot(content, wiring, scheduler.submit(Target(worktree, relPath, content), started, session.id), roster),
                    then
                )
            }
        val behind = asked.associateWith { roster.of(it)?.standIn?.leftBehind(root, deleted).orEmpty().filter { file -> file !in sources } }
        val left =
            behind.values.flatten().distinct().map { relPath ->
                val content = readSource(root.resolve(relPath)) ?: return unchecked("$relPath could not be read", sources.size)
                val run = scheduler.submit(Target(worktree, relPath, content), behind.filterValues { relPath in it }.keys, session.id)
                Triple(relPath, Snapshot(content, wiring, run, roster), null)
            }
        val runs = changed + left
        val deadline = monotonic() + settings.taskWait
        val failed = mutableMapOf<String, String>()
        val findings = mutableListOf<Pair<String, Told>>()
        val older = mutableMapOf<String, Int>()
        for ((relPath, now, then) in runs) {
            for (analyzer in asked.filter { it in now.analyses && it !in failed }) {
                when (val reading = now.introduced(analyzer, then, deadline, sources.size == 1)) {
                    Reading.Pending -> failed[analyzer] = "$analyzer did not finish in time"

                    is Reading.Unreliable -> failed[analyzer] = "$analyzer could not check $relPath"

                    is Reading.Findings -> {
                        findings += reading.list.map { analyzer to Told(relPath, root.resolve(relPath), it) }
                        val all = now.analyses.getValue(analyzer).join().verdict.findings.size
                        older.merge(analyzer, (all - reading.list.size).coerceAtLeast(0), Int::plus)
                    }
                }
            }
        }
        val answered = able.filterValues { it.none(failed::containsKey) }
        if (answered.isEmpty()) {
            return unchecked(failed.values.first(), sources.size)
        }
        val answering = answered.values.flatten()
        return Review(
            "",
            sources.size,
            findings.filter { (analyzer, _) -> analyzer in answering }.map { it.second },
            answering.sumOf { older[it] ?: 0 },
            answered.keys.toList()
        )
    }

    /**
     * The baselines the branch changes only in entries about files it also changes or deletes. The analyzers read a baseline as
     * it is now, so such a change shows in what they find in those files and says nothing about any other file.
     */
    private fun settled(root: Path, changes: BranchChanges, deleted: List<String>): List<String> {
        val baselines = changes.files.filter { it.endsWith(".xml") && "baseline" in it.substringAfterLast('/').lowercase() }
        if (baselines.isEmpty()) {
            return emptyList()
        }
        val touched = (changes.files + deleted).mapTo(mutableSetOf()) { it.substringAfterLast('/') }
        return baselines.filter { readBaselineChanges(root, changes.base, it, ::baselined)?.let(touched::containsAll) == true }
    }

    /** The files the analyzers say the entries on [line] of a baseline are about. */
    private fun baselined(line: String): List<String> =
        roster.analyzers.flatMap { it.standIn.baselined(line) }

    private fun unchecked(why: String, files: Int): Review =
        Review(why, files, null, 0, emptyList())
}

private const val NOT_SYNCED = "a build is not synced as the checkout is now"
private const val MAX_SCRIPT_BYTES = 65_536
private const val MAX_REVIEWED = 400
private const val MAX_REVIEWED_COMPILING = 40
