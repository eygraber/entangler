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

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Deadlines
import com.toasttab.entangler.Quiet
import com.toasttab.entangler.Roster
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.workspace.Survey
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/** What an analyzer can say by some deadline about a snapshot, or about the change from one snapshot to another. */
internal sealed interface Reading {
    /** An analysis it needs has not finished. */
    data object Pending : Reading

    /** An analysis it needs cannot be believed, which leaves [withheld] findings unsaid. */
    class Unreliable(
        val withheld: Int
    ) : Reading

    class Findings(
        val list: List<Finding>
    ) : Reading
}

/**
 * One version of a file and the analyses running or finished for it.
 *
 * @param wiring what the checkout's builds were known to wire when the snapshot was taken
 * @param analyses the analyses started for it, or null when they are yet to be planned
 * @param roster says whose word rests on whose
 */
internal class Snapshot(
    val content: String,
    wiring: Wiring,
    analyses: Map<String, CompletableFuture<Analysis>>?,
    private val roster: Roster,
) {
    /** What the checkout's builds were known to wire when its analyses were last planned, or when it was taken while they are not. */
    var wiring = wiring
        private set

    /** The analyses running or finished for it, and none until they are planned. */
    var analyses: Map<String, CompletableFuture<Analysis>> = analyses.orEmpty()
        private set

    /** Whether its analyses were planned. One whose were not says nothing yet. */
    var planned = analyses != null
        private set

    /** Takes [started] as its analyses. */
    fun plan(started: Map<String, CompletableFuture<Analysis>>) {
        analyses = started
        planned = true
    }

    /** Notes that planning its analyses again for [wired] gave what it has. */
    fun stands(wired: Wiring) {
        wiring = wired
    }

    /** The analyzers whose analysis of this snapshot has gone into a reply. */
    val folded = mutableSetOf<String>()

    /** The findings those analyses say the session introduced that no reply has had room for yet, each with its key. */
    val untold = mutableListOf<Pair<Finding, String>>()

    /** Whether each analysis of this snapshot is the one [other] has, or has finished with what that one finished with. */
    fun agrees(other: Snapshot): Boolean =
        analyses.keys == other.analyses.keys &&
            analyses.all { (analyzer, mine) ->
                val theirs = other.analyses.getValue(analyzer)
                val now = mine.getNow(null)?.verdict
                val then = theirs.getNow(null)?.verdict
                mine === theirs ||
                    (now != null && then != null && now.outcome == then.outcome && now.findings == then.findings && now.errors == then.errors)
            }

    /**
     * What [analyzer] says about this snapshot by [deadline], a [monotonic] reading. It is not believed when its analysis did not
     * come out whole, or when the formatter could not work on the content: a file with conflict markers in it, or one a command
     * is partway through rewriting, is not source yet. An analyzer that cannot tell that its input did not compile is believed
     * only when type resolution on the same content succeeded.
     */
    fun reading(analyzer: String, deadline: Duration): Reading {
        val said = (await(analyses[analyzer] ?: return Reading.Unreliable(0), deadline) ?: return Reading.Pending).verdict
        val grounded = grounded(analyzer, deadline) ?: return Reading.Pending
        return if (said.outcome == Outcome.OK && grounded) Reading.Findings(said.findings) else Reading.Unreliable(said.findings.size)
    }

    /**
     * Whether everything the word of [analyzer] rests on holds of this snapshot, as far as the analyses it has say. Null when
     * one of them has not finished by [deadline].
     */
    fun grounded(analyzer: String, deadline: Duration): Boolean? =
        roster
            .under(analyzer)
            .mapNotNull { (ground, by) -> analyses[by]?.let { ground to (await(it, deadline) ?: return null).verdict.outcome } }
            .all { (ground, outcome) -> ground.holds(outcome) }

    /**
     * What [analyzer] says the change from [baseline] to this snapshot introduced, by [deadline]. A file that did not exist has
     * no baseline, and every finding in it is introduced. A baseline the analyzer cannot be believed about leaves it unknown what
     * was there before, so nothing is said.
     *
     * An analyzer that resolves types reads the other files as they are now, so once the session has changed another file the
     * earlier content is no measure: it may not compile against them, or may already show what their change brought about.
     * Unless the file is [alone] among the session's changes, everything such an analyzer finds is introduced.
     */
    fun introduced(analyzer: String, baseline: Snapshot?, deadline: Duration, alone: Boolean): Reading {
        val now = reading(analyzer, deadline)
        if (roster.establishes(analyzer, Ground.COMPILES) && now is Reading.Unreliable) {
            return uncompiled(analyzer, baseline, deadline) ?: now
        }
        if (now !is Reading.Findings || (!alone && roster.compiles(analyzer))) {
            return now
        }
        return when (val before = baseline?.reading(analyzer, deadline) ?: Reading.Findings(emptyList())) {
            Reading.Pending -> before
            is Reading.Unreliable -> Reading.Unreliable(now.list.size)
            is Reading.Findings -> Reading.Findings(introduced(now.list, content, before.list, baseline?.content))
        }
    }
}

/**
 * The compiler errors [analyzer], which resolves types, vouches for in [this] snapshot, as what the change from [baseline]
 * introduced. They are believed when the file is new or its content before compiled against the same classes, which shows those
 * classes are whole. Null when there are none to believe, as in content the formatter could not work on, which is not source yet.
 */
private fun Snapshot.uncompiled(analyzer: String, baseline: Snapshot?, deadline: Duration): Reading? {
    val errors = analyses[analyzer]?.getNow(null)?.verdict?.errors.orEmpty()
    if (errors.isEmpty()) {
        return null
    }
    if (!(grounded(analyzer, deadline) ?: return Reading.Pending)) {
        return null
    }
    val before = baseline?.let { await(it.analyses[analyzer] ?: return null, deadline) ?: return Reading.Pending }
    return if (baseline == null || before?.verdict?.outcome == Outcome.OK) Reading.Findings(errors) else null
}

/**
 * What a session knows about one file it has changed.
 *
 * @property holder the session, as the scheduler knows the agent session that holds the compiler sessions its analyses use
 */
internal class FileState(
    val worktree: Worktree,
    val relPath: String,
    val holder: String
) {
    /** The file before the session first changed it. Null content means the file did not exist. */
    var baseline: Snapshot? = null
    var baselineKnown = false
    var current: Snapshot? = null
    var edited = false

    /** The file as it was when the agent was told that an analyzer could not say what is in it, or null when it never was. */
    var unanalyzed: Snapshot? = null

    /** The file as it was when a turn's end last left that unsaid because git was rewriting its checkout, or null when none did. */
    var spared: Snapshot? = null

    /** The source sets the agent was last told the file uses and no worktree has built, none when its last analyses named none. */
    var lacking: List<Unbuilt> = emptyList()

    /** The subagent that last changed the file and has not stopped, or null when the file is the session's own agent's. */
    var owner: String? = null

    /** The findings the agent has been told about, by key. One that is gone when a turn ends is forgotten, so it is told again if it comes back. */
    val delivered = mutableSetOf<String>()

    /** Whether its analyses are to be planned again off the events' threads, and that has not begun. */
    var queued = false

    /** Whether the sync its analysis depends on is to be asked for when its analyses are next planned off the events' threads. */
    var needed = false

    /** Ends once the planning last asked for off the events' threads has ended. */
    var upkeep: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

    /** What a reply about the file may wait for: that planning, and then the analyses of the file as it was and as it is. */
    fun outstanding(): List<CompletableFuture<*>> =
        if (upkeep.isDone) listOfNotNull(baseline, current).flatMap { it.analyses.values }.filter { !it.isDone } else listOf(upkeep)
}

/**
 * A checkout the session works in, which is not always the directory it was started in.
 *
 * @property entered when the session first had to do with the checkout. What differed from its commit before then is not the
 * session's doing
 */
internal class Checkout(
    val worktree: Worktree,
    val entered: Instant
) {
    /** The commit the checkout was at when the session last looked. */
    var commit: String? = null

    /** When each file a look took in was last modified, so a later look takes it in again only once it has changed. */
    val seen = mutableMapOf<String, FileTime>()

    /** A look at the checkout that is under way or not folded into the session yet. */
    var survey: CompletableFuture<Survey?>? = null

    /**
     * Whether a look at the checkout left nothing for the next look and started after every tool call of the session that could
     * have changed a file in it unseen, which is any call but an edit or a read. Another look then has nothing of the session's
     * to find.
     */
    var looked = false

    /** When the last look at the checkout started, a [monotonic] reading. */
    var lookStarted: Duration = Duration.ZERO

    /** Whether a turn's end found git rewriting the checkout, and the session's files in it are yet to be read again. */
    var rewritten = false

    /** The subagent whose shell command here started last since a look after its end was taken in. What a look finds is its doing. */
    var commander: String? = null

    /** When that command ended, a [monotonic] reading, or null while it runs. */
    var commandEnded: Duration? = null
}

/**
 * When a session's shell commands ran in one checkout: a span from each command's start to its end, or to the end of the last
 * of several that ran at once. The latest [MAX_SPANS] are kept apart and the earlier ones as one.
 */
internal class Shells {
    private class Span(
        val start: Instant,
        var end: Instant?
    )

    private val spans = ArrayDeque<Span>()
    private var open = 0

    /** Notes that a command started [at] then. */
    @Synchronized
    fun began(at: Instant) {
        if (open == 0) {
            spans += Span(at, null)
            if (spans.size > MAX_SPANS) {
                val first = spans.removeFirst()
                val second = spans.removeFirst()
                spans.addFirst(Span(first.start, second.end))
            }
        }
        open++
    }

    /** Notes that a command ended [at] then. One whose start was not heard of, or was taken to have ended, runs the last span on. */
    @Synchronized
    fun ended(at: Instant) {
        open = maxOf(open - 1, 0)
        if (open == 0) {
            spans.lastOrNull()?.end = at
        }
    }

    /** Notes [at] a moment by which every command has ended, as a turn's end is: a command whose end was not heard of ends then. */
    @Synchronized
    fun rested(at: Instant) {
        if (open > 0) {
            open = 0
            spans.lastOrNull()?.end = at
        }
    }

    /** Whether a command was running [at] then. */
    @Synchronized
    fun covers(at: Instant): Boolean =
        spans.any { it.start <= at && it.end?.let { end -> at <= end } != false }
}

internal class Session(
    val id: String
) {
    /**
     * Held while what the session knows is read or changed. An event lets go of it while it waits, so that the events of the
     * session's other agents are not kept waiting with it.
     */
    val turn = ReentrantLock()

    /** Runs [block] with [turn] let go, which the caller holds once, and takes it again. */
    inline fun <T> away(block: () -> T): T {
        turn.unlock()
        try {
            return block()
        } finally {
            turn.lock()
        }
    }

    /** When the session last sent an event, a reading of the clock its idle time is measured by. */
    @Volatile
    var heard: Duration = Duration.ZERO

    /**
     * Whether the session went idle and gave up what its files held and how they were analyzed. Its next event reads the
     * files again.
     */
    var resting = false

    /** The files the session has changed, by real path: a file reached through a link is the same file. */
    val files = mutableMapOf<Path, FileState>()

    /** When the session last sent an event. */
    @Volatile
    var lastEvent: Instant = Instant.EPOCH

    /** Findings in the files a branch changes that the agent was told about when it asked Gradle to check them. */
    val reviewed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The checkouts the session was started in, edited a file in or named in a shell command, by root. */
    val checkouts = mutableMapOf<Path, Checkout>()

    /** When the session's shell commands ran in each checkout a command of its concerned, by root. */
    val shells = ConcurrentHashMap<Path, Shells>()

    /** The subagents whose tool calls the session has heard of and that have not stopped, by id. */
    val running = mutableSetOf<String>()

    /** The findings the last end of a turn or of a subagent found left in place. */
    var left: List<Told> = emptyList()

    /** Whether the agent has been told which Gradle tasks the analyzers repeat. */
    var greeted = false

    /** What Gradle said of builds it could not configure, as far as the agent has been told. */
    val unconfigured = mutableSetOf<String>()

    /** Whether the agent has been told that files it changed wait on the sync under way. */
    var awaiting = false

    /** What tells apart the syncing under way that a turn's end has waited for. An end waits for a build's syncing once. */
    var awaited: Set<Any> = emptySet()

    /**
     * Gives up the content of each file the session changed, as it was before and as it is, with the analyses of both, and
     * what the looks at its checkouts found. Which files it changed and what the agent was told of them stays.
     */
    fun rest() {
        resting = true
        files.values.removeIf { !it.edited }
        for (state in files.values) {
            state.baseline = null
            state.baselineKnown = false
            state.current = null
            state.spared = null
        }
        for (checkout in checkouts.values) {
            checkout.survey = null
            checkout.looked = false
        }
    }
}

/**
 * The sessions that sent an event within the time they are kept for. One that has not is forgotten, with the files it edited.
 *
 * A session that has sent no event for the idle time rests: it keeps which files it changed and what the agent was told, and
 * gives up the rest, which is most of what it holds in memory.
 *
 * @param kept how long after its last event a session is remembered
 * @param idle how long after its last event a session rests
 * @param now the clock both are measured by, a reading like [monotonic]'s
 * @param clock the time of day, by which a session's last event is known to be recent
 * @param deadlines where each session's idle time waits, from its last event
 * @param release closes the compiler sessions the session of an id held, and returns how many
 */
internal class Sessions(
    kept: Duration,
    private val idle: Duration,
    private val now: () -> Duration,
    private val clock: InstantSource,
    private val deadlines: Deadlines,
    private val release: (String) -> Int
) {
    private val editors = ConcurrentHashMap<Path, Session>()
    private val holders = ConcurrentHashMap<Path, Session>()
    private val quiets = ConcurrentHashMap<String, Quiet>()
    private val sessions =
        Caffeine
            .newBuilder()
            .expireAfterAccess(kept)
            .ticker { now().toNanos() }
            .executor(Runnable::run)
            .removalListener<String, Session> { id, session, _ ->
                editors.values.removeIf { it === session }
                holders.values.removeIf { it === session }
                quiets.remove(id)?.cancel()
            }
            .build<String, Session>()
    private val rests = AtomicInteger()
    private val closed = AtomicInteger()

    val size: Int
        get() {
            sessions.cleanUp()
            return sessions.estimatedSize().toInt()
        }

    /** How many of the sessions are resting. */
    val resting: Int
        get() = sessions.asMap().values.count { it.resting }

    /** How many times a session went to rest, and how many compiler sessions that closed. */
    val rested: Pair<Int, Int>
        get() = rests.get() to closed.get()

    fun get(id: String): Session =
        sessions.get(id) { Session(id) }.also { session ->
            session.lastEvent = clock.instant()
            session.heard = now()
            quiets.computeIfAbsent(id) { Quiet(deadlines, idle, now) { idled(session) } }.touch()
        }

    private fun idled(session: Session) {
        if (session.turn.isLocked) {
            quiets[session.id]?.touch()
        } else {
            rest()
        }
    }

    /**
     * Has each session rest that has sent no event for the idle time, and closes the compiler sessions it held that no other
     * session holds. A session whose event is being handled is not idle. Returns how many went to rest.
     */
    fun rest(): Int {
        val quiet = now() - idle
        var rested = 0
        for (session in sessions.asMap().values) {
            if (session.resting || session.heard > quiet || !session.turn.tryLock()) {
                continue
            }
            try {
                if (session.heard <= quiet) {
                    session.rest()
                    closed.addAndGet(release(session.id))
                    rested++
                }
            } finally {
                session.turn.unlock()
            }
        }
        rests.addAndGet(rested)
        return rested
    }

    /** Records that [session] edited [file] itself, which makes the file that session's over any that saw it change in a shell command. */
    fun edits(session: Session, file: Path) {
        editors[file] = session
        holders[file] = session
    }

    /**
     * Whether [file] is [session]'s, a look of which found it changed in the checkout at [root] and last modified [written]
     * then. It is the session's whose shell command was running there then, when only one session's was. Otherwise it stays
     * with the session a look gave it to last or that edited it itself, while that one has sent an event within
     * [EDITOR_QUIET], and else it is [session]'s. A file another session edited itself is not [session]'s. Whose the file is
     * found to be is remembered.
     */
    fun takes(session: Session, root: Path, file: Path, written: Instant?): Boolean {
        if (editedByAnother(session, file)) {
            return false
        }
        val ran = if (written == null) emptyList() else sessions.asMap().values.filter { it.shells[root]?.covers(written) == true }
        val others = ran.filter { it !== session }
        val holder =
            when {
                ran.isEmpty() || (others.isNotEmpty() && others.size < ran.size) -> holder(file) ?: session
                others.isEmpty() -> session
                else -> others.first()
            }
        holders[file] = holder
        return holder === session
    }

    /** Whether a session other than [session] holds [file]: it edited it itself, or [takes] found it to be that session's. */
    fun heldByAnother(session: Session, file: Path): Boolean =
        editedByAnother(session, file) || holder(file)?.let { it !== session } == true

    /** The session [takes] found [file] to be the doing of last, while it has sent an event within [EDITOR_QUIET]. */
    private fun holder(file: Path): Session? {
        val holder = holders[file] ?: return null
        if (holder.lastEvent < clock.instant() - EDITOR_QUIET) {
            holders.remove(file, holder)
            return null
        }
        return holder
    }

    /** Whether a session other than [session] edited [file] itself and has sent an event within [EDITOR_QUIET]. */
    fun editedByAnother(session: Session, file: Path): Boolean {
        val editor = editors[file] ?: return false
        if (editor === session) {
            return false
        }
        if (editor.lastEvent < clock.instant() - EDITOR_QUIET) {
            editors.remove(file, editor)
            return false
        }
        return true
    }

    /** How many sessions sent an event within the last [span]. */
    fun active(span: Duration): Int {
        val since = clock.instant() - span
        return sessions.asMap().values.count { it.lastEvent >= since }
    }
}

/** What [future] has by [deadline], a [monotonic] reading, or has now when that has passed. Null when it has nothing, or failed. */
internal fun <T : Any> await(future: CompletableFuture<out T?>, deadline: Duration): T? {
    val remaining = deadline - monotonic()
    return runCatching { if (remaining.isPositive) future.get(remaining.toNanos(), TimeUnit.NANOSECONDS) else future.getNow(null) }
        .getOrNull()
}

/** Identifies a finding by what it says about which line of text, so it survives the line moving. */
internal fun signature(finding: Finding, lines: List<String>): String =
    "${finding.analyzer}|${finding.rule}|${finding.message}|${lines.getOrNull(finding.line - 1)?.trim().orEmpty()}"

/**
 * One key per finding, numbering repeats of the same signature so each is tracked on its own. A key begins with [by], the
 * analyzer that produced the findings. For a compiler error, [by] differs from the finding's own analyzer.
 */
internal fun keys(by: String, findings: List<Finding>, lines: List<String>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return findings.map { finding ->
        val base = "$by|${signature(finding, lines)}"
        "$base#${seen.merge(base, 1, Int::plus)}"
    }
}

/** The findings in [current] that [baseline] does not account for. */
internal fun introduced(current: List<Finding>, currentText: String, baseline: List<Finding>, baselineText: String?): List<Finding> {
    val accounted = mutableMapOf<String, Int>()
    val baselineLines = baselineText?.lines().orEmpty()
    for (finding in baseline) {
        accounted.merge(signature(finding, baselineLines), 1, Int::plus)
    }
    val lines = currentText.lines()
    return current.filter { finding ->
        val key = signature(finding, lines)
        val left = accounted[key] ?: 0
        if (left > 0) {
            accounted[key] = left - 1
        }
        left == 0
    }
}

/** How long after its last event a session still keeps the files it edited from other sessions: an ended session is quiet. */
private val EDITOR_QUIET = Duration.ofMinutes(5)

/** How many spans of a session's shell commands in one checkout are kept apart. */
private const val MAX_SPANS = 64
