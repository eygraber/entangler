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

import com.toasttab.entangler.analyzer.api.AnalyzerProvider
import com.toasttab.entangler.cli.Check
import com.toasttab.entangler.cli.Commands
import com.toasttab.entangler.cli.Format
import com.toasttab.entangler.cli.Status
import com.toasttab.entangler.engine.AnalyzerHost
import com.toasttab.entangler.engine.BaselineSlices
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.MODELS_KEPT
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.gitDirectory
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.InstantSource
import java.util.ServiceLoader
import java.util.concurrent.CompletableFuture
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.system.exitProcess
import com.github.benmanes.caffeine.cache.Scheduler as CacheScheduler

/** Serves the installation that [args] name after `serve`, and exits with the status the worker ends with, or with 2 for any other [args]. */
fun main(args: Array<String>) {
    exitProcess(run(args.toList(), System.getenv()))
}

/**
 * Serves the installation that [arguments] name after `serve`, with [environment] as the worker's settings, and returns the
 * status the process ends with once the worker has ended. Any other [arguments] print how the program is used and return 2.
 */
internal fun run(arguments: List<String>, environment: Map<String, String>): Int {
    val home = arguments.takeIf { it.size == 2 && it[0] == "serve" }?.let { homeOf(Path.of(it[1]).toAbsolutePath().normalize(), environment) }
    if (home == null) {
        System.err.println("usage: serve <installation>, started by bin/entangle, which names the port and the directories")
        return 2
    }
    val log = WorkerLog(home.logs.resolve("worker.log"), InstantSource.system())
    return Worker(home, environment, log, Timers(log::failure), ::monotonic).serve()
}

/**
 * The process, one per port, that keeps the analyzers warm and answers every harness.
 *
 * @param environment the settings the worker is started with
 * @param now the clock everything the worker times is measured by, a reading like [monotonic]'s
 */
internal class Worker(
    private val home: Home,
    environment: Map<String, String>,
    private val log: WorkerLog,
    private val deadlines: Deadlines,
    private val now: () -> Duration
) {
    private val watching = FileSystems.getDefault().newWatchService()
    private val watcher = DirectoryWatcher(watching, notified(watching), log::failure)
    private val worktrees = Worktrees(watcher)
    private val settings = Settings(home, environment)
    private val toolchain = Toolchain(FRESH)
    private val disk = Disk(FRESH, UNUSED, now)
    private val baselines = BaselineSlices(home.scratch, disk)
    private val shadows = Shadows(home.scratch, disk, settings.sessionIdle, now)
    private val extensions = home.extensionJars.map { it.name }
    private val providers = ServiceLoader.load(AnalyzerProvider::class.java).toList()
    private val roster: Roster = Roster(providers.flatMap { it.sections }) { providers.flatMap { it.analyzers(host) } }
    private val wirings =
        Wirings(
            home,
            disk,
            toolchain,
            { Thread.ofVirtual().name("wiring").start(it) },
            watcher,
            CacheScheduler.systemScheduler(),
            GradleProcess,
            InstantSource.system()::instant,
            roster,
            log::line,
        )
    private val models =
        ModuleModels(FRESH, { Thread.ofVirtual().name("classpaths").start(it) }, InstantSource.system(), wirings::preferred, wirings::of)
    private val host = AnalyzerHost(home, settings, toolchain, wirings, models, baselines, shadows, disk)
    private val analyzers = roster.analyzers
    private val cache = ResultCache(RESULTS_IN_MEMORY)
    private val stats = Stats(Journal(home.logs, "stats"), InstantSource.system(), log::failure)
    private val trims: Trailing = Trailing(deadlines, settings.sessionIdle, TRIM_STEP, now, ::trim)
    private val scheduler =
        Scheduler(
            analyzers = analyzers,
            cache = cache,
            warmUpRuns = settings.warmUpRuns,
            stats = stats,
            history = SessionHistory(settings.sessionIdle, InstantSource.system()),
            holders = Holders(settings.agentLimit),
            now = now,
            deadlines = deadlines,
            runLimit = RUN_LIMIT,
            stalled = ::stalled,
            ended = { trims.note() },
            onError = log::failure,
        )
    private val idle: Quiet = Quiet(deadlines, settings.idleLimit, now, ::idled)
    private val events = Journal(home.logs, "events")
    private val sessions = Sessions(SESSION_KEPT, settings.agentIdle, now, InstantSource.system(), deadlines, scheduler::released)
    private val guidance =
        Guidance(
            worktrees,
            wirings,
            scheduler,
            roster,
            sessions,
            events,
            settings,
            stats,
            home.launcher,
            HEARD_WITHIN,
            InstantSource.system(),
        )
    private val updates =
        Updates(BuildConfig.COMMIT, home.update, home.launcher, InstantSource.system()) {
            if (home.source && gitDirectory(home.root) != null) mainCommit(home.root) else null
        }
    private val check = Check(worktrees, wirings, scheduler)
    private val fronts: Fronts = Fronts(HARNESSES, ::hook, ::command, check::timings, { idle.resume() }, log::failure)
    private val commands =
        Commands(
            home,
            Path.of(System.getProperty("user.home")),
            settings,
            stats,
            events,
            worktrees,
            wirings,
            Status(home, settings, updates, sessions, fronts, scheduler, cache, worktrees, wirings, toolchain, extensions) { watcher.size },
            check,
            Format(worktrees, wirings, analyzers.sortedBy { it.cost }.map { it::format }),
            HARNESSES,
        )
    private val ended = CompletableFuture<Int>()
    private var collected = Duration.ZERO
    private var measured = now()
    private var statsWritten = measured
    private var swept: Duration? = null

    /** Held for as long as this is the machine's worker. A field, so that it is not collected and released while the worker runs. */
    private var lock: FileLock? = null

    /**
     * Serves until the worker stalls, idles or is told to stop, and returns the status its process ends with. Returns 0 at once
     * when another worker serves the installation, and 1 when the port is taken.
     */
    fun serve(): Int {
        home.run.createDirectories(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(OWNER_ONLY)))
        listOf(home.logs, home.cache, home.scratch).forEach { it.createDirectories() }
        lock = FileChannel.open(home.lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).tryLock()
        if (lock == null) {
            return 0
        }
        shadows.clear()
        baselines.clear()
        Runtime.getRuntime().addShutdownHook(
            Thread {
                home.socket.deleteIfExists()
                stats.close()
            }
        )
        try {
            fronts.listenHttp(home.port)
        } catch (failure: IOException) {
            log.failure("http listener", failure)
            System.err.println("entangler: port ${home.port} is taken, perhaps by another installation's worker. $PORT_ADVICE")
            return 1
        }
        home.given.writeText(given(HARNESSES))
        fronts.listenUnix(home.socket)
        log.line("ready pid=${ProcessHandle.current().pid()} port=${fronts.httpPort}")
        Thread.ofVirtual().name("updates").start(updates::refresh)
        Thread.ofVirtual().name("sweep").start(::tidy)
        idle.touch()
        return ended.join()
    }

    /** Answers the launcher's command of [words], and ends the worker once the answer of one that ends it has had its time to be sent. */
    private fun command(words: List<String>): String {
        val reply = commands.run(words)
        reply.exit?.let { status -> deadlines.after(STOP_DELAY) { ended.complete(status) } }
        return reply.text
    }

    private fun stalled(run: String) {
        log.line("$run has run for more than ${RUN_LIMIT.toMinutes()} minutes, so this worker ends and the next event starts another")
        ended.complete(1)
    }

    /** Ends the worker that has heard no event for the idle limit, unless a harness holds an MCP connection open. */
    private fun idled() {
        if (fronts.mcpConnections.get() == 0) {
            log.line("idle exit")
            ended.complete(0)
        }
    }

    /** Closes what the analyzers have not used for the idle time, the kept trees among them, and sweeps the scratch directory. */
    private fun trim() {
        scheduler.trim(settings.sessionIdle)
        tidy()
    }

    /**
     * Deletes what has lain in the scratch directory for a day and is not the running worker's, and the stored models of
     * repositories that are gone or unused for 14 days, when the last sweep is an hour old.
     */
    @Synchronized
    private fun tidy() {
        val time = now()
        if (swept?.let { time - it < SWEEP_EVERY } == true) {
            return
        }
        swept = time
        sweep(home.scratch, SCRATCH_OWNED, SCRATCH_KEPT, InstantSource.system()).forEach { log.line("deleted $it, unused for a day") }
        sweepModels(home.sync, MODELS_KEPT, InstantSource.system()).forEach {
            log.line("deleted $it, whose checkout is gone or unused for 14 days")
        }
    }

    /**
     * Records what the process is using when the last record is half a minute old, and writes the stats down when the last
     * writing is ten minutes old. Called for each event, so that a worker nothing happens to records nothing.
     */
    @Synchronized
    private fun measure() {
        val time = now()
        val since = time - measured
        if (since < MEASURE_EVERY) {
            return
        }
        val collecting = Duration.ofMillis(ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime })
        val runtime = Runtime.getRuntime()
        stats.record("heap used MB", (runtime.totalMemory() - runtime.freeMemory()) / MEGABYTE)
        if (since < MEASURE_EVERY.multipliedBy(2)) {
            stats.record("collecting µs per half minute", collecting - collected)
        }
        collected = collecting
        measured = time
        if (time - statsWritten >= STATS_EVERY) {
            statsWritten = time
            Thread.ofVirtual().name("stats").start(stats::flush)
        }
    }

    private fun hook(event: Event): Answer {
        val started = now()
        idle.touch()
        trims.note()
        try {
            val answer = guidance.handle(event)
            val opening = event.moment in SESSION_OPENERS
            if (opening) {
                Thread.ofVirtual().name("updates").start(updates::refresh)
            }
            val difference = if (opening && settings.mode() != Mode.OFF) updates.tell(event.session) else null
            return if (difference == null) answer else answer.copy(notice = difference)
        } finally {
            measure()
            stats.record("hook µs|${event.harness.name}|${event.moment.label}", now() - started)
            stats.record("sessions active within a minute", sessions.active(ACTIVE).toLong())
        }
    }
}

private const val RESULTS_IN_MEMORY = 4_000
private const val PORT_ADVICE = "Stop that, or name another port in ENTANGLER_PORT."
private const val OWNER_ONLY = "rwx------"

/** What the worker keeps in its scratch directory and clears itself: the kept trees, the baseline slices and an empty directory. */
private val SCRATCH_OWNED = setOf("shadow", "baseline", "empty")
private val SCRATCH_KEPT = Duration.ofDays(1)
private val SWEEP_EVERY = Duration.ofHours(1)
internal const val MEGABYTE = 1024 * 1024
private val MEASURE_EVERY = Duration.ofSeconds(30)
private val TRIM_STEP = Duration.ofSeconds(30)
private val STOP_DELAY = Duration.ofMillis(100)

/** How long a run may take before the worker gives itself up: a run that hangs cannot be ended alone, and holds up the runs behind it. */
private val RUN_LIMIT = Duration.ofMinutes(5)
private val STATS_EVERY = Duration.ofMinutes(10)
private val ACTIVE = Duration.ofMinutes(1)
private val SESSION_KEPT = Duration.ofHours(12)

// The shortest hook timeout a harness is given is five seconds.
private val HEARD_WITHIN = Duration.ofSeconds(4)
private val SESSION_OPENERS = setOf(Moment.SESSION_START, Moment.PROMPT)

/** Every harness on the class path, each named by its module in `META-INF/services`. */
private val HARNESSES = ServiceLoader.load(Harness::class.java).toList()

/**
 * What the launcher reads to tell a hook another harness runs: each variable a harness gives the hooks it runs, and that
 * harness's name, on a line. A harness may run the command hooks in another's settings beside its own, and its own hooks tell
 * the worker of that session.
 */
internal fun given(harnesses: List<Harness>): String =
    harnesses.flatMap { harness -> harness.setup.given.map { "$it ${harness.name}\n" } }.joinToString("")
