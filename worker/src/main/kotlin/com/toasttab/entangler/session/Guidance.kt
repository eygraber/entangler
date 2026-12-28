package com.toasttab.entangler.session

import com.toasttab.entangler.Journal
import com.toasttab.entangler.Mode
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Stats
import com.toasttab.entangler.analyzer.api.COMPILER
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.workspace.DETEKT_TYPED
import com.toasttab.entangler.workspace.LINT
import com.toasttab.entangler.workspace.Survey
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readHead
import com.toasttab.entangler.workspace.readSource
import com.toasttab.entangler.workspace.readSurvey
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.concurrent.withLock
import kotlin.io.path.notExists

/**
 * Decides what each hook event starts, waits for and says.
 *
 * Analysis starts as early as the content is known: on read, and before an edit runs. A reply carries only findings the session's
 * own changes introduced and that it has not been told about. Whatever is not ready when a reply is due goes out with a later one.
 *
 * A session works in every checkout it edits a file in or names in a shell command, not only the one it was started in. After a
 * shell command each checkout it concerns is looked at for files the command changed or committed, off the event's thread. A file
 * that differed from its checkout's commit before the session first had to do with that checkout is not the session's doing.
 *
 * A harness may run subagents inside a session. A file belongs to the subagent that last changed it, by an edit or by a shell
 * command, and its findings are told to that subagent and held at its end. Once the subagent has stopped, the file and what is
 * left in it are the session's own agent's, which is told as if nothing had been said.
 *
 * @param launcher the command that checks and formats files, which the advice names
 * @param heardWithin how long after an event arrives its reply is still read
 */
internal class Guidance(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val scheduler: Scheduler,
    private val sessions: Sessions,
    private val log: Journal,
    private val settings: Settings,
    private val stats: Stats,
    launcher: Path,
    private val heardWithin: Duration,
) {
    private val wording = Wording(launcher)
    private val gradle = GradleAdvice(worktrees, wirings, scheduler, settings, stats, wording)
    private val background = Executors.newVirtualThreadPerTaskExecutor()

    @Volatile
    var lastEvent: Instant = Instant.now()
        private set

    fun handle(event: Event): Answer {
        lastEvent = Instant.now()
        if (settings.mode() == Mode.OFF) {
            return Answer()
        }
        val session = sessions.get(event.session)
        val arrived = monotonic()
        session.turn.withLock {
            val started = monotonic()
            val heard = started - arrived < heardWithin
            val record = Record()
            val fresh = mutableListOf<Told>()
            var blocked: String? = null
            var advice: String? = null
            if (session.resting) {
                wake(session)
            }
            val concerned = enter(session, event)
            recheck(session)
            val actor = event.agent
            if (actor != null && event.moment != Moment.SUBAGENT_STOP) {
                session.running += actor
            }
            when (event.moment) {
                Moment.SESSION_START -> advice = greet(session, concerned)

                Moment.BEFORE_TOOL -> {
                    before(session, event)
                    if (event.command != null) {
                        commands(concerned, actor, ended = null)
                    }
                    if (event.command != null && heard) {
                        val deadline = monotonic() + settings.editWait
                        fold(session, deadline)
                        val found = gather(session, actor, deadline, record)
                        val advised = gradle.advise(session, event)
                        record.tasks = advised?.record
                        advice = advised?.note
                        fresh += found.filterNot { it in advised?.told.orEmpty() }
                    }
                }

                Moment.AFTER_TOOL -> {
                    fold(session, monotonic())
                    val edited = after(session, event)
                    if (heard) {
                        fresh += gather(session, actor, monotonic() + (if (edited) settings.editWait else Duration.ZERO), record)
                    }
                    if (edited && record.analyzed) {
                        stats.record(
                            if (record.late.isEmpty()) "edit replies|complete" else "edit replies|late|${record.late.joinToString("+")}",
                            1
                        )
                    }
                    if (event.edited.isEmpty() && event.read == null) {
                        session.checkouts.values.forEach { it.looked = false }
                    }
                    if (event.command != null) {
                        commands(concerned, actor, ended = monotonic())
                        concerned.forEach { look(session, it) }
                    }
                }

                Moment.PROMPT -> if (heard) {
                    if (!session.greeted) {
                        advice = greet(session, concerned)
                    }
                    fold(session, monotonic())
                    fresh += gather(session, actor, monotonic(), record)
                }

                Moment.STOP -> {
                    event.running?.let { listed -> (session.running - listed).forEach { release(session, it) } }
                    if (heard && !event.held) {
                        blocked = stop(session, event, record, fresh)
                    }
                }

                Moment.SUBAGENT_STOP -> if (actor != null) {
                    if (heard && !event.held) {
                        blocked = stop(session, event, record, fresh)
                    }
                    if (blocked == null) {
                        release(session, actor)
                    }
                }
            }
            log.append(record.entry(event, started, fresh, blocked != null))
            val byAnalyzer = fresh.groupingBy { it.finding.analyzer }.eachCount()
            byAnalyzer.forEach { (analyzer, count) -> stats.record("findings told|$analyzer", count.toLong()) }
            if (blocked != null) {
                return Answer(hold = blocked)
            }
            val notes =
                listOfNotNull(
                    advice,
                    unconfigured(session),
                    if (heard && event.moment in DURING) awaiting(session, actor, event) else null,
                    wording.introduced(fresh, record.later).takeIf { fresh.isNotEmpty() }
                )
            return Answer(advice = notes.joinToString("\n").takeIf { notes.isNotEmpty() })
        }
    }

    /**
     * Reads again the files of a session that rested: each as it is now, against what its checkout's commit holds, which is
     * what an edit goes by that found no baseline. A file git cannot answer for is left out until the session changes it
     * again. What the agent was told of each file stays told.
     */
    private fun wake(session: Session) {
        session.resting = false
        for ((root, states) in session.files.values.filter { it.edited }.groupBy { it.worktree.root }) {
            val committed = readCommitted(root, "HEAD", states.map { it.relPath })
            for (state in states) {
                if (committed == null) {
                    state.edited = false
                } else {
                    establishBaseline(state, committed[state.relPath])
                    refresh(state)
                }
            }
        }
    }

    /**
     * Notes that the subagent [actor] has a shell command in [concerned] that [ended] then, or is under way when that is null.
     * A command of the session's own agent changes nothing about whose doing a look's finds are.
     */
    private fun commands(concerned: List<Checkout>, actor: String?, ended: Duration?) {
        if (actor != null) {
            concerned.forEach {
                it.commander = actor
                it.commandEnded = ended
            }
        }
    }

    /**
     * Makes the files of the subagent [agent], which has stopped, the session's own agent's. What the subagent was told of them
     * is forgotten, so that what is left is told again.
     */
    private fun release(session: Session, agent: String) {
        session.running -= agent
        session.checkouts.values.filter { it.commander == agent }.forEach { it.commander = null }
        for (state in session.files.values.filter { it.owner == agent }) {
            state.owner = null
            state.delivered.clear()
            state.current?.folded?.clear()
            state.current?.untold?.clear()
        }
    }

    /** What Gradle said when the build of a file the session changed last failed to sync, told once for as long as it stands. */
    private fun unconfigured(session: Session): String? {
        val said = session.files.values.filter { it.edited }.firstNotNullOfOrNull { wirings.failure(it.worktree, it.relPath) } ?: return null
        return if (session.unconfigured.add(said)) wording.unconfigured(said) else null
    }

    /**
     * The sync under way that what type resolution says of [state]'s file waits on, or null when it waits on none: until the
     * build is synced as the checkout has it now, what the file compiles against is not known.
     */
    private fun syncing(state: FileState): Wirings.Syncing? =
        state.current?.takeIf { DETEKT_TYPED in it.analyses }?.let { wirings.syncing(state.worktree, state.relPath) }

    /** That files of [actor] wait on a sync under way, told once for as long as some do. */
    private fun awaiting(session: Session, actor: String?, event: Event): String? {
        val waiting = mine(session, actor).mapNotNull { state -> syncing(state)?.let { state to it } }
        val told = session.awaiting
        session.awaiting = waiting.isNotEmpty()
        return if (told || waiting.isEmpty()) null else awaiting(waiting, event, finishing = false)
    }

    private fun awaiting(waiting: List<Pair<FileState, Wirings.Syncing>>, event: Event, finishing: Boolean): String {
        val states = waiting.map { it.first }
        return wording.awaiting(
            states.map { it.worktree.root.resolve(it.relPath) },
            states.map { it.worktree.root }.distinct(),
            waiting.first().second,
            event.cwd,
            finishing
        )
    }

    /**
     * The standing advice for the checkout the session runs in. A session is told at each start, and at a prompt when it has not
     * been told yet, which is the case in a checkout whose builds were not synced when it started.
     */
    private fun greet(session: Session, concerned: List<Checkout>): String? =
        concerned.firstOrNull()?.let { wirings.of(it.worktree).tasks }
            ?.let { tasks -> wording.standing(tasks.common(), tasks.covered.values.any { LINT in it }) }
            ?.also { session.greeted = true }

    /**
     * Analyzes again what was analyzed before a sync changed what the checkout's builds are known to wire: a file that no
     * analyzer covered then may be covered now, as it was before the session changed it and as it is.
     */
    private fun recheck(session: Session) {
        for (state in session.files.values) {
            val wiring = wirings.of(state.worktree)
            state.baseline?.takeIf { it.wiring !== wiring }?.let { state.baseline = snapshot(state, it.content) }
            state.current?.takeIf { it.wiring !== wiring }?.let { state.current = snapshot(state, it.content) }
        }
    }

    /**
     * Takes each file as it is before the edit as its baseline, and starts analyzing what the edit proposes. The file's state is
     * left alone until the edit has happened: one that is refused or fails leaves nothing to report. A file that is there and
     * cannot be read gets no baseline here.
     */
    private fun before(session: Session, event: Event) {
        for (file in event.edited) {
            val state = state(session, file) ?: continue
            val disk = readSource(file)
            if (disk != null || file.notExists()) {
                establishBaseline(state, disk)
            }
            event.proposed(disk)?.let { scheduler.submit(Target(state.worktree, state.relPath, it), holder = session.id) }
        }
    }

    /**
     * Starts analyzing a file that was read, and takes in each file that was edited. An edited file with no baseline yet is
     * compared with what its checkout's commit holds, and left out while git cannot say what that is. Returns whether a file was
     * taken in.
     */
    private fun after(session: Session, event: Event): Boolean {
        event.read?.let { file ->
            val (worktree, relPath) = worktrees.find(file) ?: return@let
            val content = readSource(file)
            if (content != null && worktree.root.resolve(relPath) !in session.files) {
                scheduler.submit(Target(worktree, relPath, content), holder = session.id)
            }
        }
        val edited = mutableSetOf<FileState>()
        for (file in event.edited) {
            val state = state(session, file) ?: continue
            val disk = readSource(file) ?: continue
            if (!state.baselineKnown) {
                val committed = readCommitted(state.worktree.root, "HEAD", listOf(state.relPath)) ?: continue
                establishBaseline(state, committed[state.relPath])
            }
            state.edited = true
            state.owner = event.agent
            sessions.edits(session, state.worktree.root.resolve(state.relPath))
            wirings.need(state.worktree, state.relPath)
            submit(state, disk)
            edited += state
        }
        replan(session, edited)
        return edited.isNotEmpty()
    }

    /**
     * What to refuse the end of the turn, or of the subagent [event] names, with: the files that hold findings it introduced
     * and left in place. Each checkout is looked at first, unless a look at it started after the session's last tool call that
     * could have changed a file unseen. That is known only of a harness that tells of every tool call. A subagent's end looks
     * only at a checkout its own shell command may have changed since the last look. A file of a subagent that has not stopped
     * does not hold the session's turn.
     *
     * @param fresh receives the findings a refusal tells the agent for the first time
     * @return null when the turn may end
     */
    private fun stop(session: Session, event: Event, record: Record, fresh: MutableList<Told>): String? {
        val asked = monotonic()
        val actor = event.agent
        val looks =
            session.checkouts.values.filter { actor == null || it.commander == actor }.mapNotNull { checkout ->
                val look = if (checkout.looked && event.harness.setup.tellsEveryCall) checkout.survey else survey(checkout)
                look?.let { checkout to it }
            }
        looks.forEach { (checkout, look) ->
            checkout.survey = null
            adopt(session, checkout, look.join())
        }
        stats.record("tree state at stop µs", monotonic() - asked)
        val edited = mine(session, actor)
        edited.forEach(::refresh)
        val deadline = monotonic() + settings.stopWait
        edited.filter { syncing(it) != null }.forEach { state ->
            wirings.settle(state.worktree, state.relPath, (deadline - monotonic()).coerceAtLeast(Duration.ZERO))
        }
        recheck(session)
        fresh += gather(session, actor, deadline, record)
        val alone = alone(session)
        val byState = edited.associateWith { unresolved(it, alone) }
        val unresolved = byState.flatMap { (state, findings) -> findings.values.flatten().map { told(state, it) } }
        record.unresolved = unresolved.size
        record.resolved = byState.entries.sumOf { (state, findings) -> resolved(state, findings) }
        session.left = unresolved
        val holding = byState.filterValues { found -> found.values.any { it.isNotEmpty() } }.keys
        val waiting = edited.mapNotNull { state -> syncing(state)?.let { state to it } }
        return when {
            holding.isNotEmpty() ->
                wording.remaining(holding.map { it.worktree.root.resolve(it.relPath) }, holding.map { it.worktree.root }.distinct(), event.cwd)

            waiting.isNotEmpty() -> awaiting(waiting, event, finishing = true).also { session.awaiting = true }

            else -> null
        }
    }

    /** The findings the last end of a turn or of a subagent in the session [id] found left in place, of which its reply names only the files. */
    fun left(id: String): List<Told> =
        sessions.get(id).left

    /**
     * Folds every analysis that finishes by [deadline], a [monotonic] reading, and returns findings in the files of [actor], a
     * subagent or with null the session's own agent, that it has not been told, as many as a reply holds. The rest stay untold and go out with later replies. Nothing is told about a file that no longer
     * holds what was analyzed: it is taken in as it is now. Nor about one another session has edited itself since. A compiler
     * error waits while a look at a checkout is under way: a shell command may have changed the file it is about another file's
     * use of.
     */
    private fun gather(session: Session, actor: String?, deadline: Duration, record: Record): List<Told> {
        val fresh = mutableListOf<Told>()
        val alone = alone(session)
        val unsettled = session.checkouts.values.any { it.survey != null }
        for (state in mine(session, actor)) {
            val current = state.current ?: continue
            val lines by lazy { current.content.lines() }
            val unsynced = unsynced(state, current)
            for (analyzer in current.analyses.keys - current.folded) {
                if (analyzer == DETEKT_TYPED && unsynced) {
                    record.pending++
                    record.late += analyzer
                    continue
                }
                when (val reading = current.introduced(analyzer, state.baseline, deadline, alone)) {
                    Reading.Pending -> {
                        record.pending++
                        record.late += analyzer
                        continue
                    }

                    is Reading.Findings ->
                        current.untold += reading.list.zip(keys(analyzer, reading.list, lines)).filter { it.second !in state.delivered }

                    is Reading.Unreliable -> record.withheld += reading.withheld
                }
                current.folded += analyzer
                record.note(state.relPath, analyzer, current.analyses.getValue(analyzer).join())
            }
            val room = current.untold.filter { !unsettled || it.first.analyzer != COMPILER }.take(MAX_TOLD - fresh.size)
            if (room.isNotEmpty() && readSource(state.worktree.root.resolve(state.relPath)) != current.content) {
                refresh(state)
                continue
            }
            room.forEach { (finding, key) ->
                state.delivered += key
                fresh += told(state, finding)
            }
            current.untold -= room.toSet()
            record.later += current.untold.size
        }
        return fresh
    }

    /**
     * The files the session has changed that are [actor]'s, a subagent's or with null its own agent's, but for those another
     * session has edited itself since, which are that session's.
     */
    private fun mine(session: Session, actor: String?): List<FileState> =
        session.files.values.filter {
            it.edited && it.owner == actor && !sessions.editedByAnother(session, it.worktree.root.resolve(it.relPath))
        }

    /**
     * Waits for the looks under way at the checkouts of the session [id] and takes in what they found, so that a test need not
     * guess when a look's own thread has done so.
     */
    fun settle(id: String) {
        val session = sessions.get(id)
        session.turn.withLock {
            for (checkout in session.checkouts.values) {
                checkout.survey?.let { look ->
                    look.join()
                    fold(session, checkout, look)
                }
            }
        }
    }

    /**
     * Everything finished analyses say the session introduced into the file as it is now, by the analyzer whose analysis says so.
     * Type resolution says nothing while the build is not synced as the checkout has it.
     */
    private fun unresolved(state: FileState, alone: Boolean): Map<String, List<Finding>> {
        val current = state.current ?: return emptyMap()
        val now = monotonic()
        val said = if (unsynced(state, current)) current.analyses.keys - DETEKT_TYPED else current.analyses.keys
        return said.associateWith { (current.introduced(it, state.baseline, now, alone) as? Reading.Findings)?.list.orEmpty() }
    }

    /**
     * Whether what type resolution says of [current], what [state]'s file holds now, is of a build that is not synced as the
     * checkout has it: a sync it waits on is under way, or one has ended since it was planned.
     */
    private fun unsynced(state: FileState, current: Snapshot): Boolean =
        syncing(state) != null || current.wiring !== wirings.of(state.worktree)

    /** Whether the session has changed at most one file, so that no finding in it can come from a change to another. */
    private fun alone(session: Session): Boolean =
        session.files.values.count { it.edited } <= 1

    /**
     * How many of the findings the agent was told about in a file are gone, [present] being the ones still there. Those are
     * forgotten, so one that comes back is told again. A finding of an analyzer that cannot say now is neither.
     */
    private fun resolved(state: FileState, present: Map<String, List<Finding>>): Int {
        val current = state.current
        val now = monotonic()
        val saying = current?.analyses?.keys.orEmpty().filter { current?.reading(it, now) is Reading.Findings }
        val lines = current?.content?.lines().orEmpty()
        val there = present.flatMapTo(mutableSetOf()) { (analyzer, findings) -> keys(analyzer, findings, lines) }
        val gone = state.delivered.filter { key -> key !in there && (current == null || saying.any { key.startsWith("$it|") }) }
        state.delivered -= gone.toSet()
        return gone.size
    }

    /**
     * The checkouts [event] concerns: the ones its shell command concerns, or without a command the one the session runs in. On
     * first sight of a checkout, its commit and the time are recorded.
     */
    private fun enter(session: Session, event: Event): List<Checkout> {
        val concerned = event.command?.let { worktrees.concerned(it, event.cwd) } ?: listOfNotNull(event.cwd?.let(worktrees::at))
        return concerned.map { checkout(session, it) }
    }

    private fun checkout(session: Session, worktree: Worktree): Checkout =
        session.checkouts.getOrPut(worktree.root) { Checkout(worktree).also { it.commit = readHead(worktree.root) } }

    /** Looks at [checkout] for files a shell command changed, off the event's thread, and folds what it finds once the session is free. */
    private fun look(session: Session, checkout: Checkout) {
        val asked = monotonic()
        val look = survey(checkout)
        checkout.survey = look
        look.thenRunAsync(
            {
                stats.record("tree state after a shell command µs", monotonic() - asked)
                session.turn.withLock { fold(session, checkout, look) }
            },
            background,
        )
    }

    /** Folds every look that is finished by [deadline], a [monotonic] reading, or finished already when that has passed. */
    private fun fold(session: Session, deadline: Duration) {
        for (checkout in session.checkouts.values) {
            val look = checkout.survey ?: continue
            if (look.isDone || await(look, deadline) != null) {
                fold(session, checkout, look)
            }
        }
    }

    private fun fold(session: Session, checkout: Checkout, look: CompletableFuture<Survey?>) {
        if (checkout.survey === look) {
            checkout.survey = null
            adopt(session, checkout, look.join())
        }
    }

    /** Starts a look at [checkout] as the session knows it now, off the event's thread. */
    private fun survey(checkout: Checkout): CompletableFuture<Survey?> {
        checkout.looked = true
        checkout.lookStarted = monotonic()
        val since = checkout.commit
        val seen = checkout.seen.toMap()
        val entered = FileTime.from(checkout.entered)
        return CompletableFuture.supplyAsync({ readSurvey(checkout.worktree.root, since, entered, seen) }, background)
    }

    /**
     * Makes the files [survey] found the session's own: what each had before is its baseline, and what it has now is analyzed.
     * A file another session edited itself stays that session's. A file of the session's that no longer differs from the
     * commit, as after a command put it back or deleted it, is taken in as it is now. A file new to the session is the doing
     * of the subagent whose shell command here started last, while it has not stopped and no look after that command's end was
     * taken in before this one.
     */
    private fun adopt(session: Session, checkout: Checkout, survey: Survey?) {
        checkout.looked = checkout.looked && survey?.whole == true
        survey ?: return
        checkout.commit = survey.commit ?: checkout.commit
        checkout.seen += survey.modified
        val owner = checkout.commander?.takeIf { it in session.running }
        if (checkout.commandEnded?.let { checkout.lookStarted >= it } == true) {
            checkout.commander = null
        }
        val adopted = mutableSetOf<FileState>()
        for ((relPath, before) in survey.changed) {
            if (sessions.editedByAnother(session, checkout.worktree.root.resolve(relPath))) {
                continue
            }
            val state = state(session, checkout.worktree.root.resolve(relPath)) ?: continue
            establishBaseline(state, before)
            if (!state.edited) {
                state.owner = owner
            }
            state.edited = true
            wirings.need(state.worktree, state.relPath)
            refresh(state)
            adopted += state
        }
        val root = checkout.worktree.root
        for (state in session.files.values.filter {
            it.edited && it.worktree.root == root && it !in adopted && it.relPath !in survey.differing
        }) {
            if (readSource(root.resolve(state.relPath)) != state.current?.content) {
                refresh(state)
                adopted += state
            }
        }
        replan(session, adopted)
    }

    /**
     * Plans again the analyses of the session's files other than the ones that just [changed]: an analyzer that reads other
     * files of a module answers anew once one of them has changed.
     */
    private fun replan(session: Session, changed: Set<FileState>) {
        if (changed.isEmpty()) {
            return
        }
        for (state in session.files.values.filter { it.edited && it !in changed }) {
            state.baseline = state.baseline?.let { again(state, it) }
            state.current = state.current?.let { again(state, it) }
        }
    }

    /** Takes in what [state]'s file holds now. */
    private fun refresh(state: FileState) {
        val disk = readSource(state.worktree.root.resolve(state.relPath))
        if (disk == null) {
            state.current = null
        } else {
            submit(state, disk)
        }
    }

    private fun state(session: Session, file: Path): FileState? {
        val (worktree, relPath) = worktrees.find(file) ?: return null
        checkout(session, worktree)
        return session.files.getOrPut(worktree.root.resolve(relPath)) { FileState(worktree, relPath, session.id) }
    }

    private fun establishBaseline(state: FileState, content: String?) {
        if (!state.baselineKnown) {
            state.baseline = content?.let { snapshot(state, it) }
            state.baselineKnown = true
        }
    }

    /**
     * Takes [content] as what the file holds now, and plans the analyses of the file again as it was and as it is: what an
     * analyzer reads besides the file, such as its rules or a module that was not built yet, may have changed since.
     */
    private fun submit(state: FileState, content: String) {
        state.baseline = state.baseline?.let { again(state, it) }
        state.current = state.current?.takeIf { it.content == content }?.let { again(state, it) } ?: snapshot(state, content)
    }

    /** [snapshot] when planning its analyses again gives what it has, and otherwise a snapshot of the same content with the new ones. */
    private fun again(state: FileState, snapshot: Snapshot): Snapshot =
        snapshot(state, snapshot.content).let { planned -> if (planned.agrees(snapshot)) snapshot else planned }

    private fun snapshot(state: FileState, content: String): Snapshot =
        Snapshot(content, wirings.of(state.worktree), scheduler.submit(Target(state.worktree, state.relPath, content), holder = state.holder))

    private fun told(state: FileState, finding: Finding): Told =
        Told(state.relPath, state.worktree.root.resolve(state.relPath), finding)
}

/** The moments of a turn at which an agent is told that its files wait on a sync. */
private val DURING = setOf(Moment.BEFORE_TOOL, Moment.AFTER_TOOL, Moment.PROMPT)
