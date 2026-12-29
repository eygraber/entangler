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

import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.log.LoggedAnalysis
import com.toasttab.entangler.log.LoggedEvent
import com.toasttab.entangler.log.TasksAsked
import com.toasttab.entangler.log.ToldFinding
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.toMicros
import java.time.Duration
import java.time.Instant

/**
 * What handling one event did, which becomes its line in the event log. The line holds file paths and what the analyzers said,
 * and never a file's content.
 *
 * @property late the analyzers that had not finished when the reply was due
 * @property pending how many analyses those were
 * @property withheld how many findings went unsaid because their analyzer could not be believed
 * @property later how many findings the reply had no room for, which go out with later ones
 * @property unresolved at a turn's end, how many findings the session introduced are still there, or -1 at any other event
 * @property resolved at a turn's end, how many findings the agent was told about are gone
 * @property unanalyzed at a turn's end, how many of the session's files an analyzer could not say anything about
 * @property released the subagents a turn's end took to have stopped, whose files became the session's own agent's
 * @property tasks what was made of the Gradle tasks a shell command asked for
 */
internal class Record {
    private val analyses = mutableListOf<LoggedAnalysis>()
    val late = sortedSetOf<String>()
    var pending = 0
    var withheld = 0
    var later = 0
    var unresolved = -1
    var resolved = -1
    var unanalyzed = 0
    val released = mutableListOf<String>()
    var tasks: TasksAsked? = null

    /** Whether an analysis finished in time for the reply or was awaited in vain. */
    val analyzed: Boolean
        get() = analyses.isNotEmpty() || pending > 0

    /**
     * Notes the [analysis] of the file at [relPath] that went into the reply. Of what the analyzer said about it only the start of
     * the first line is kept: a failure's later lines may quote the file.
     */
    fun note(relPath: String, analyzer: String, analysis: Analysis) {
        analyses +=
            LoggedAnalysis(
                file = relPath,
                analyzer = analyzer,
                outcome = analysis.verdict.outcome.name,
                micros = analysis.took.toMicros(),
                cached = analysis.cached,
                findings = analysis.verdict.findings.size,
                note = analysis.verdict.note?.lineSequence()?.firstOrNull()?.take(NOTE_KEPT),
                against = analysis.verdict.against,
            )
    }

    /**
     * The log's line for [event].
     *
     * @param at the time of day it arrived
     * @param started when handling it began, a [monotonic] reading
     * @param fresh the findings its reply tells the agent for the first time
     */
    fun entry(event: Event, at: Instant, started: Duration, fresh: List<Told>, blocked: Boolean): LoggedEvent =
        LoggedEvent(
            at = at.toEpochMilli(),
            session = event.session,
            harness = event.harness.name,
            event = event.moment.label,
            agent = event.agent,
            tool = event.tool,
            micros = (monotonic() - started).toMicros(),
            pending = pending,
            withheld = withheld,
            later = later,
            blocked = blocked,
            unresolved = unresolved.takeIf { it >= 0 },
            resolved = resolved.takeIf { unresolved >= 0 },
            unanalyzed = unanalyzed.takeIf { unresolved >= 0 },
            listed = event.listed.ifEmpty { null },
            released = released.toList().ifEmpty { null },
            tasks = tasks,
            analyses = analyses.toList(),
            told = fresh.map { ToldFinding(it.relPath, it.finding.analyzer, it.finding.rule, it.finding.line) },
        )
}

private const val NOTE_KEPT = 300
