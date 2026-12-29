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

package com.toasttab.entangler.workspace

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Scheduler
import com.toasttab.entangler.CHECKOUT
import com.toasttab.entangler.Disk
import com.toasttab.entangler.Home
import com.toasttab.entangler.Kept
import com.toasttab.entangler.Roster
import com.toasttab.entangler.UNUSED
import com.toasttab.entangler.Watch
import com.toasttab.entangler.Watching
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.sha256
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tomlj.Toml
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Keeps each worktree's [Wiring] and brings it up to date by asking Gradle.
 *
 * A sync runs `sync/model.init.gradle` in one build of one worktree and stores what every project reported in the cache, in a
 * file named for the build logic the worktree had. A worktree whose build logic matches a stored model uses it, whichever
 * worktree it was read in, and within it each project's entry is the one synced with the build script the worktree has now.
 * While there is no such model or entry the newest one answers. A sync in the background, one at a time, follows only when
 * [need] says a file of the worktree matters to someone. Looking at a worktree's wiring never starts one.
 *
 * Of one build of one worktree at most one sync runs and at most one waits. A sync that waits reads the files as they are when
 * it starts, so asking again while it waits adds nothing. Asking while one runs is remembered once, and is asked again when that
 * one ends. A sync that runs is stopped, with nothing stored, as soon as someone asks for one of files that are no longer what
 * it began with.
 *
 * A worktree's wiring is looked at again when the directories its build logic and its stored models are in say something
 * changed, not after a time. A change that reaches no session, such as a branch switched in a terminal, is then followed by
 * a sync for the files that mattered to someone before it.
 *
 * @param refresher runs the look at a worktree that a change to its build logic sets off
 * @param watching tells of changes to the directories a worktree's build logic and stored models are in
 * @param expiry drops what is kept for a worktree nothing has asked about for half an hour, when that time comes
 * @param runner runs Gradle for a sync
 * @param clock tells the time of day
 */
internal class Wirings(
    private val home: Home,
    private val disk: Disk,
    private val toolchain: Toolchain,
    private val refresher: Executor,
    private val watching: Watching,
    expiry: Scheduler,
    private val runner: SyncRunner,
    private val clock: () -> Instant,
    private val roster: Roster,
    private val log: (String) -> Unit,
) {
    /**
     * @property asked names what the sync was to read
     * @property said what Gradle said went wrong when the sync failed, or when the one before it failed to read the same
     */
    private class Attempt(
        val at: Instant,
        val running: Boolean,
        val failed: Boolean,
        val asked: Asked,
        val said: String?
    ) {
        /** What Gradle said went wrong, for a sync that is to read [asked]. */
        fun saidFor(asked: Asked): String? =
            said.takeIf { this.asked == asked }
    }

    /**
     * Names what a sync would read for a module as the worktree has it.
     *
     * @property logic the name of the build logic, or null when git cannot list it
     * @property own names the module's build scripts, the build's settings scripts and the module's source sets
     */
    private data class Asked(
        val logic: String?,
        val own: String
    )

    /**
     * A sync that runs.
     *
     * @property before the files of the build logic there were when it began
     * @property stop completed to have it end with nothing stored
     * @property own what it was asked for and what those who asked while it ran named, of each module, as [Asked.own], by the
     * first to ask
     */
    private class Running(
        val started: Instant,
        val before: List<String>,
        val stop: CompletableFuture<Unit> = CompletableFuture(),
        val own: MutableMap<String, String> = ConcurrentHashMap()
    )

    /**
     * The syncs of one build of one worktree, read and written by whoever holds it.
     *
     * @property waiting whether a sync is queued and has not begun
     * @property follow a file someone asked a sync for while [running] ran
     */
    private class Line(
        var waiting: Boolean = false,
        var running: Running? = null,
        var follow: String? = null
    )

    /**
     * A sync under way.
     *
     * @property elapsed how long it has run
     * @property usual how long the last sync of the same build in the same checkout took, or null when this worker has seen none
     * @property pending what tells the build's syncing from every other: the same from when a sync of the build is asked for,
     * through its wait to begin and each sync that follows a stopped one, until none of the build is under way
     */
    class Syncing(
        val elapsed: Duration,
        val usual: Duration?,
        val pending: Any,
    )

    /**
     * A build's model synced from build logic like the worktree's, its newest model, the name of that build logic and the files
     * it is in, which are null when git cannot list them.
     */
    private class Found(
        val exact: BuildModel?,
        val newest: BuildModel?,
        val logic: String?,
        val files: List<String>?
    ) {
        val model = exact ?: newest
    }

    /** A stored model as read, or with a null [model] one this worker does not read. */
    private class Loaded(
        val stamp: String,
        val characters: Int,
        val model: BuildModel?
    )

    /**
     * What is watched for a worktree, and what a change there is to bring about.
     */
    private class Watched(
        val watch: Watch
    ) {
        /** Whether everything the worktree's build logic is in is watched. When it is not, [need] looks again every time. */
        @Volatile
        var whole = false

        /** Where the worktree's build logic is, as the last look found it. */
        @Volatile
        var logic = Logic(emptySet(), emptySet(), emptySet(), emptySet())

        /** A file someone needed of each module, by the module, for asking again after a change no session made. */
        val needed = ConcurrentHashMap<String, String>()

        /** 0 when no look is set off, 1 while one runs, and more when a change came while it ran. */
        val looking = AtomicInteger()
    }

    /**
     * Where a worktree's build logic is.
     *
     * @property builds the directories of its builds, whose own scripts and properties count
     * @property plugins the directories its script plugins and version catalogs are in
     * @property trees the directories all of whose files count: `buildSrc` and the builds it includes
     * @property stores where the models of its builds are stored
     */
    private class Logic(
        val builds: Set<Path>,
        val plugins: Set<Path>,
        val trees: Set<Path>,
        val stores: Set<Path>
    ) {
        /** Whether a change to [entry] may change the build logic or the models that answer for it. */
        fun holds(entry: Path): Boolean {
            val name = entry.name
            val directory = entry.parent
            return trees.any { entry.startsWith(it) } ||
                entry in plugins ||
                (directory in builds && name in LOGIC_NAMES) ||
                (directory in plugins && PLUGIN_ENDINGS.any(name::endsWith)) ||
                (directory in stores && name.endsWith(MODEL_ENDING))
        }
    }

    private val watched = ConcurrentHashMap<Worktree, Watched>()
    private val views =
        Kept<Worktree, Wiring>(UNUSED, ::monotonic, expiry, ::look) { worktree -> watched.remove(worktree)?.watch?.close() }
    private val loaded =
        Caffeine
            .newBuilder()
            .maximumWeight(MODEL_CHARACTERS_KEPT)
            .weigher<Path, Loaded> { _, loaded -> loaded.characters }
            .executor(Runnable::run)
            .build<Path, Loaded>()
    private val attempts = ConcurrentHashMap<String, Attempt>()
    private val lines = ConcurrentHashMap<String, Line>()
    private val finishing = ConcurrentHashMap<String, CompletableFuture<Unit>>()
    private val took = ConcurrentHashMap<String, Duration>()
    private val preferred = ConcurrentHashMap<Path, List<String>>()

    /** When this worker last wrote that a repository's stored models are in use, by their directory. */
    private val marked = ConcurrentHashMap<Path, Instant>()
    private val syncing = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("sync").factory())

    /** The worktree's wiring as looked at since its build logic last changed. The first call after a change does the looking. Starts no sync. */
    fun of(worktree: Worktree): Wiring =
        views.get(worktree)

    /**
     * Asks for a sync of each build that was not synced as the worktree is now, as far as analyzing [relPath] depends on it. For
     * a file a session changed or someone asked to have checked: reading a file or naming a checkout is no reason to run Gradle
     * in it. A file of a build's logic is a reason to look at the worktree again first, without waiting to be told of it.
     */
    fun need(worktree: Worktree, relPath: String) {
        of(worktree)
        val file = worktree.root.resolve(relPath)
        val watching = watched[worktree]
        watching?.needed?.put(worktree.moduleOf(relPath).orEmpty(), relPath)
        if (watching == null || !watching.whole || watching.logic.holds(file)) {
            changed(worktree, file)
        }
        outdated(worktree, relPath).forEach { (build, reason) -> request(worktree, build, relPath, reason) }
    }

    /** Has the next look at [worktree] read [entry] as it is now, or everything when what changed is not known. */
    private fun changed(worktree: Worktree, entry: Path?) {
        if (entry == null) {
            disk.changed()
            toolchain.changed()
        } else {
            disk.changed(entry)
            toolchain.changed(entry)
        }
        views.changed(worktree)
    }

    /**
     * What the watch of [worktree] says changed: [entry], or with null anything. When that may change the build logic or the
     * models, the worktree is looked at again and a sync is asked for the files that were needed of it.
     */
    private fun told(worktree: Worktree, entry: Path?) {
        val watching = watched[worktree] ?: return
        if (entry != null && !watching.logic.holds(entry)) {
            return
        }
        changed(worktree, entry)
        if (watching.looking.getAndIncrement() == 0) {
            refresher.execute { follow(worktree, watching) }
        }
    }

    /** Looks at [worktree] again, and once more for as long as changes come while it looks. */
    private fun follow(worktree: Worktree, watching: Watched) {
        do {
            watching.looking.set(1)
            try {
                watching.needed.values.toList().forEach { relPath ->
                    outdated(worktree, relPath).forEach { (build, reason) -> request(worktree, build, relPath, reason) }
                }
            } catch (failure: Exception) {
                log("look at ${worktree.root} after a change failed: $failure")
            }
        } while (!watching.looking.compareAndSet(1, 0))
    }

    /** The builds that were not synced as the worktree is now, as far as analyzing [relPath] depends on them, each with the reason. */
    fun outdated(worktree: Worktree, relPath: String): List<Pair<String, String>> =
        of(worktree).outdated(relPath, worktree.moduleOf(relPath))

    /** How many syncs are asked for or running. A sync is counted from the moment [need] or [sync] asks for it. */
    fun underWay(): Int =
        attempts.values.count { it.running }

    /**
     * Adds the variants that [tasks], the tasks a command in [worktree] asks for with the analyzers each runs, run them for in
     * the projects that hold [files] to the ones that worktree's files are analyzed for from now on. Tasks that name no variant
     * add nothing.
     */
    fun prefer(worktree: Worktree, tasks: Map<String, Set<String>>, files: List<String>) {
        val wiring = of(worktree)
        val variants =
            files
                .mapNotNull { wiring.owner(it) }
                .distinct()
                .flatMap { project ->
                    tasks.flatMap { (task, analyzers) -> analyzers.flatMap { roster.of(it)?.standIn?.variants(project, task).orEmpty() } }
                }
                .distinct()
        if (variants.isNotEmpty()) {
            preferred.merge(worktree.root, variants) { before, asked -> (before + asked).distinct() }
        }
    }

    /** The variants to analyze [worktree]'s files for, when commands there have asked for tasks that name some. */
    fun preferred(worktree: Worktree): List<String> =
        preferred[worktree.root].orEmpty()

    /** The sync under way of a build that analyzing [relPath] waits on, or null when none is. */
    fun syncing(worktree: Worktree, relPath: String): Syncing? =
        outdated(worktree, relPath).firstNotNullOfOrNull { (build, _) ->
            val key = key(worktree, build)
            attempts[key]?.takeIf { it.running }?.let { Syncing(Duration.between(it.at, clock()), took[key], finishing[key] ?: it.at) }
        }

    /** Waits, for no longer than [limit], for the syncs under way of the builds that analyzing [relPath] waits on. Says whether there were any. */
    fun settle(worktree: Worktree, relPath: String, limit: Duration): Boolean {
        val under = outdated(worktree, relPath).mapNotNull { (build, _) -> finishing[key(worktree, build)] }
        for (sync in under) {
            try {
                sync.get(limit.toMillis(), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
            }
        }
        return under.isNotEmpty()
    }

    /**
     * What Gradle said went wrong when the build that holds [relPath] last failed to sync, while what that sync read is as the
     * worktree has it now. Null when the last sync went through or something it read has changed since.
     */
    fun failure(worktree: Worktree, relPath: String): String? {
        if (attempts.values.none { it.said != null }) {
            return null
        }
        val build = of(worktree).owner(relPath)?.build.orEmpty()
        val attempt = attempts[key(worktree, build)]?.takeIf { it.said != null } ?: return null
        return attempt.saidFor(asked(worktree, find(worktree, build), build, worktree.moduleOf(relPath)))
    }

    private fun key(worktree: Worktree, build: String): String =
        "${worktree.root}|$build"

    /** Names what a sync of the build would read for the module as the worktree has it, so that a later change to it is another reason to sync. */
    private fun asked(worktree: Worktree, found: Found, build: String, module: String?): Asked {
        val root = worktree.root
        val sets = module?.let { runCatching { root.resolve("$it/src").listDirectoryEntries().map { set -> set.name }.sorted() }.getOrNull() }
        return Asked(found.logic, "${disk.identity(own(build, module).map(root::resolve))} $sets")
    }

    /** The build scripts of the module and the settings scripts of the build, relative to the checkout. */
    private fun own(build: String, module: String?): List<String> =
        BUILD_SCRIPTS.map { listOfNotNull(module, it).joinToString("/") } + SETTINGS.map { inBuild(build, it) }

    /**
     * Whether the module's sync inputs, as [found] and [asked] give them for the worktree now, differ from those [running]
     * began with: a build logic file is gone, a build logic file, a version catalog or one of the module's own scripts was
     * written since, or the module is not as the first request during the sync named it.
     */
    private fun changed(running: Running, root: Path, found: Found, asked: Asked, build: String, module: String?): Boolean {
        val named = running.own.putIfAbsent(module.orEmpty(), asked.own)
        val files = found.files.orEmpty()
        return (named != null && named != asked.own) ||
            running.before.any { it !in files } ||
            written(root, files + catalogs(build) + own(build, module), running.started)
    }

    private fun written(root: Path, files: List<String>, since: Instant): Boolean =
        files.any { root.resolve(it).toFile().lastModified() > since.toEpochMilli() }

    /** Syncs every build of the worktree now and says what came of each. */
    fun sync(worktree: Worktree): String {
        val builds = builds(worktree.root)
        if (builds.isEmpty()) {
            return "${worktree.root} has no Gradle wrapper and settings script to sync\n"
        }
        return builds.joinToString("") { build -> syncing.submit<String> { run(worktree, build, null) }.get() }
    }

    /** One line per build of the worktree: the model it would use now and any sync under way or failed. */
    fun describe(worktree: Worktree): List<String> =
        builds(worktree.root).map { build ->
            val model = find(worktree, build).model
            val state = model?.let { "${it.latest().size} projects, synced ${it.synced}" } ?: "not synced"
            val attempt = attempts[key(worktree, build)]
            val note =
                when {
                    attempt?.running == true -> ", sync under way"
                    attempt?.failed == true -> ", last sync failed, see ${home.logs.resolve(SYNC_LOG)}"
                    else -> ""
                }
            "${shown(build)}: $state$note"
        }

    private fun look(worktree: Worktree, last: Wiring?): Wiring {
        val builds = builds(worktree.root)
        watch(worktree, builds, last?.models.orEmpty())
        val found = builds.associateWith { find(worktree, it) }
        watch(worktree, builds, found.values.mapNotNull { it.newest })
        val models = found.values.mapNotNull { it.model }
        val unsynced = found.filterValues { it.exact == null }.keys.toList()
        if (last != null && last.models == models && last.unsynced == unsynced) {
            return last
        }
        val root = worktree.root
        return Wiring(
            models,
            unsynced,
            roster,
            { disk.identity(listOf(root.resolve(it))) },
            { Instant.ofEpochMilli(root.resolve(it).toFile().lastModified()) },
        )
    }

    /**
     * Watches where the build logic of [worktree] and the stored models of its builds are. It is called before the logic is
     * read, with what was known of it, so that a change while it is read is told, and again with what was read.
     *
     * @param builds the directories of the worktree's builds, relative to it
     * @param models the newest model of each build that has one, which names the builds it includes and the catalogs it follows
     */
    private fun watch(worktree: Worktree, builds: List<String>, models: List<BuildModel>) {
        val root = worktree.root
        val roots = builds.mapTo(mutableSetOf()) { root.resolve(it).normalize() }
        val catalogs = models.flatMap { it.follows }.mapNotNull { root.resolve(it.catalog).normalize().parent }
        val plugins = roots.mapTo(mutableSetOf()) { it.resolve(PLUGINS) } + catalogs
        val included = models.flatMap { it.included }.filter { !it.startsWith('/') }.map { root.resolve(it).normalize() }
        val trees = roots.mapTo(mutableSetOf()) { it.resolve(BUILD_SOURCES) } + included
        val stores = builds.mapTo(mutableSetOf()) { store(worktree.repo.main, it) }
        val watching = watched.computeIfAbsent(worktree) { Watched(this.watching.watch(::passedOver) { entry -> told(worktree, entry) }) }
        watching.logic = Logic(roots, plugins, trees, stores)
        watching.whole = watching.watch.cover(roots + plugins + stores, trees)
    }

    /** Whether [directory] under a tree of build logic holds none of it: what a build writes, and what tools keep for themselves. */
    private fun passedOver(directory: Path): Boolean =
        directory.name.startsWith('.') || (directory.name == OUTPUTS && BUILD_SCRIPTS.any { directory.resolveSibling(it).exists() })

    private fun find(worktree: Worktree, build: String): Found {
        val directory = store(worktree.repo.main, build)
        val files = runCatching { directory.listDirectoryEntries("*.json") }.getOrDefault(emptyList())
        if (files.isNotEmpty()) {
            used(directory.parent, worktree.repo.main)
        }
        val newest = files.maxByOrNull { it.toFile().lastModified() }?.let { load(it, build) }
        val logicFiles = logicFiles(worktree.root, build, newest?.included.orEmpty())
        val logic = logicFiles?.let { logic(worktree.root, it, newest?.follows.orEmpty()) }
        return Found(logic?.let { directory.resolve("$it.json") }?.takeIf { it in files }?.let { load(it, build) }, newest, logic, logicFiles)
    }

    /**
     * Writes into [repository], the directory of a repository's stored models, that the checkout at [main] uses them, when
     * this worker last did so a day ago or never. The sweep of stored models keeps what was written to lately.
     */
    private fun used(repository: Path, main: Path) {
        val now = clock()
        val last = marked[repository]
        if (last != null && Duration.between(last, now) < MARK_EVERY) {
            return
        }
        marked[repository] = now
        try {
            repository.resolve(CHECKOUT).writeText(main.toString())
        } catch (_: IOException) {
            marked.remove(repository)
        }
    }

    /** [stored] when it is a model laid out as this worker stores one. One an earlier worker stored is not read. */
    private fun current(stored: StoredModel?): StoredModel? =
        stored?.takeIf { it.format == MODEL_FORMAT }

    private fun load(file: Path, build: String): BuildModel? {
        val stamp = disk.stamp(file)
        loaded.getIfPresent(file)?.takeIf { it.stamp == stamp }?.let { return it.model }
        val attempt =
            runCatching {
                val text = file.readText()
                val model = current(StoredModel.read(text))?.let { WiringReader(roster.parsers).build(build, it) }
                Loaded(stamp, if (model == null) 1 else text.length, model)
            }
        val read = attempt.getOrNull() ?: return null
        loaded.put(file, read)
        return read.model
    }

    /**
     * The directories of the worktree's Gradle builds, relative to it: each with a tracked settings script. A build with its own
     * wrapper runs on another Gradle and is left alone. Git lists them, so a checkout git refuses to work in, such as one another
     * account owns, has none and is never synced.
     */
    private fun builds(root: Path): List<String> {
        if (!root.resolve(WRAPPER).exists()) {
            return emptyList()
        }
        val settings = git(root, listOf("ls-files", "--") + SETTINGS.flatMap { listOf(it, "*/$it") }).orEmpty()
        return settings
            .lineSequence()
            .filter(String::isNotEmpty)
            .map { it.substringBeforeLast('/', "") }
            .distinct()
            .filter {
                it.isEmpty() ||
                    !root.resolve("$it/$WRAPPER").exists()
            }
            .toList()
    }

    /**
     * Names a build's logic as the worktree has it: the content of [files], whatever of it is staged or committed. A settings
     * script counts without the lines that include projects: a new project is known by its build script, and leaves the wiring
     * of the others as it was. Version catalogs are not part of it, except for the versions a catalog pins for the analyzers
     * and for what they load, since a model holds their jars as they were with those versions. The sync script and the jars it
     * loads are, so a model read by another version of them is not taken for current.
     *
     * @param files what [logicFiles] lists for the build
     * @param follows the catalog keys that pinned those versions when the build was last synced
     */
    private fun logic(root: Path, files: List<String>, follows: List<Follow>): String {
        val contents = files.joinToString("\n") { "$it ${named(root.resolve(it))}" }
        val pinned =
            follows
                .map { "${it.catalog}:${it.key}=${toolchain.versions(root.resolve(it.catalog))[it.key]}" }
                .distinct()
                .sorted()
                .joinToString("\n")
        return sha256("$contents\n${disk.identity(listOf(home.syncScript) + home.syncJars())}\n$pinned").take(NAME_LENGTH)
    }

    /** Names what a file of the build logic holds, a settings script by what it holds besides the lines that include projects. */
    private fun named(file: Path): String =
        if (file.name in SETTINGS) {
            sha256(disk.text(file).orEmpty().lineSequence().filterNot(INCLUDE::containsMatchIn).joinToString("\n"))
        } else {
            disk.identity(listOf(file))
        }

    /**
     * The files of the logic of the build at [build] that the worktree has, tracked or not, relative to it: its root build and
     * settings scripts, `gradle.properties`, script plugins, `buildSrc` and the builds it includes. A build included from outside
     * the worktree is not among them, since git lists nothing there.
     *
     * @return null when git cannot list them
     */
    private fun logicFiles(root: Path, build: String, included: List<String>): List<String>? {
        val specs = LOGIC.map { inBuild(build, it) } + included.filter { !it.startsWith('/') }
        val listed = git(root, listOf("ls-files", "--cached", "--others", "--exclude-standard", "-z", "--") + specs) ?: return null
        return listed.split(NUL).filter { it.isNotEmpty() && root.resolve(it).isRegularFile() }.distinct().sorted()
    }

    /**
     * Asks for a sync of the build, for the file at [relPath]. One asked for because the build logic had no model is not
     * started when a sync that ended since stored one.
     */
    private fun request(worktree: Worktree, build: String, relPath: String, reason: String) {
        val key = key(worktree, build)
        val module = worktree.moduleOf(relPath)
        val found = find(worktree, build)
        if (reason == NO_MODEL && found.exact != null) {
            return
        }
        val asked = asked(worktree, found, build, module)
        val line = lines.computeIfAbsent(key) { Line() }
        val running = synchronized(line) { line.running }
        val stops = running != null && changed(running, worktree.root, found, asked, build, module)
        synchronized(line) {
            if (line.running != null) {
                if (line.running === running && stops) {
                    line.follow = relPath
                    if (running.stop.complete(Unit)) {
                        log("sync of ${worktree.root} ${shown(build)} is stopped: $reason")
                    }
                } else if (line.follow == null) {
                    line.follow = relPath
                }
                return
            }
            if (line.waiting) {
                return
            }
            val now = clock()
            val last = attempts[key]
            val rest = if (last?.failed == true) FAILED_REST else REST
            if (last != null && last.asked == asked && Duration.between(last.at, now) < rest) {
                return
            }
            line.waiting = true
            attempts[key] = Attempt(now, running = true, failed = false, asked, last?.saidFor(asked))
            finishing.computeIfAbsent(key) { CompletableFuture() }
        }
        log("sync of ${worktree.root} ${shown(build)} asked for: $reason")
        syncing.execute { run(worktree, build, relPath) }
    }

    /**
     * Syncs the build now and says what came of it.
     *
     * @param relPath the file the sync was asked for and waited to begin, or null for a sync nobody waited on
     */
    @OptIn(ExperimentalPathApi::class)
    private fun run(worktree: Worktree, build: String, relPath: String?): String {
        val root = worktree.root
        val key = key(worktree, build)
        val line = lines.computeIfAbsent(key) { Line() }
        val found = find(worktree, build)
        val module = relPath?.let(worktree::moduleOf)
        val asked = relPath?.let { asked(worktree, found, build, module) } ?: Asked(null, "")
        val started = clock()
        val running = Running(started, found.files.orEmpty())
        if (relPath != null) {
            running.own[module.orEmpty()] = asked.own
        }
        val before =
            synchronized(line) {
                if (relPath != null) {
                    line.waiting = false
                }
                line.running = running
                attempts[key]?.saidFor(asked).also { attempts[key] = Attempt(started, running = true, failed = false, asked, it) }
            }
        var failed = true
        var said = before
        val out = home.scratch.resolve("sync/${sha256(key).take(NAME_LENGTH)}")
        val result =
            try {
                out.deleteRecursively()
                out.createDirectories()
                val offline = gradle(root, build, out, offline = true, running.stop)
                val ran =
                    if (offline.exit != 0 && OFFLINE in offline.output && !running.stop.isDone) {
                        gradle(root, build, out, offline = false, running.stop)
                    } else {
                        offline
                    }
                if (running.stop.isDone) {
                    null
                } else if (ran.exit == 0) {
                    said = null
                    ingest(worktree, build, out, started, running.before).also { failed = false }
                } else {
                    said = wentWrong(ran.output) ?: before
                    "Gradle exit ${ran.exit}, see ${home.logs.resolve(SYNC_LOG)}"
                }
            } catch (failure: Exception) {
                "failed: $failure"
            } finally {
                try {
                    out.deleteRecursively()
                } catch (_: IOException) {
                }
            }
        val ended = clock()
        if (!failed) {
            took[key] = Duration.between(started, ended)
        }
        views.changed()
        val told =
            result ?: if (running.stop.isDone) {
                "a build file changed, so the sync was stopped and nothing was stored"
            } else {
                "a build file changed during the sync, so nothing was stored"
            }
        val summary = "${shown(build)}: $told in ${Duration.between(started, ended).toSeconds()} s"
        log("sync of $root $summary")
        end(worktree, build, result != null, Attempt(started, running = false, failed = failed, asked, said))
        return "$summary\n"
    }

    /**
     * Finishes the build's running sync. Requests again what was requested while it ran, when that still needs a sync, and
     * releases those waiting for the build when no sync of it is queued.
     *
     * @param kept whether [attempt] says how the sync ended, which it does not when the sync stored nothing of a build that changed
     */
    private fun end(worktree: Worktree, build: String, kept: Boolean, attempt: Attempt) {
        val key = key(worktree, build)
        val line = lines.getValue(key)
        synchronized(line) {
            line.running = null
            if (line.waiting) {
                attempts[key] = Attempt(attempt.at, running = true, attempt.failed, attempt.asked, attempt.said)
            } else if (kept) {
                attempts[key] = attempt
            } else {
                attempts.remove(key)
            }
            val follow = line.follow
            line.follow = null
            if (follow != null && !line.waiting) {
                outdated(worktree, follow).firstOrNull { it.first == build }?.let { (_, reason) -> request(worktree, build, follow, reason) }
            }
            if (!line.waiting) {
                finishing.remove(key)?.complete(Unit)
            }
        }
    }

    /**
     * Runs the build's Gradle with the sync script, which writes each project's report into [out], until it ends or [stop]
     * completes. What Gradle prints goes to a file of the run's own, and from there to the sync log.
     */
    private fun gradle(root: Path, build: String, out: Path, offline: Boolean, stop: CompletableFuture<Unit>): Ran {
        val output = out.resolveSibling("${out.name}.log")
        val heading = "${clock()} $root ${shown(build)}${if (offline) " offline" else ""}\n"
        val command =
            listOf(root.resolve(WRAPPER).toString(), "-p", root.resolve(build).toString()) +
                syncArguments(home.syncScript, home.syncJars(), out, root) +
                listOf("--no-scan", "--no-build-cache", "--console=plain", "-q") +
                listOfNotNull("--offline".takeIf { offline })
        val exit = runner.run(command, root, output, SYNC_LIMIT, stop)
        val printed = runCatching { output.readText() }.getOrDefault("")
        output.deleteIfExists()
        Files.writeString(home.logs.resolve(SYNC_LOG), heading + printed, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        return Ran(exit, printed)
    }

    /** How a run of Gradle ended and what it printed. */
    private class Ran(
        val exit: Int,
        val output: String
    )

    /** What Gradle's report of a failed build says went wrong, or null when [output] holds no such report. */
    private fun wentWrong(output: String): String? =
        output.substringAfterLast(WENT_WRONG, "").substringBefore(TRY).trim().take(FAILURE_LENGTH).takeIf { it.isNotEmpty() }

    /**
     * Stores what the projects reported into [out], next to what the model for the same build logic already held.
     *
     * @param before the files of the build logic there were when the sync began
     * @return null, with nothing stored, when a file of the build logic, a project's build script or a version catalog was
     * written after [started], or one of [before] is gone: what Gradle read is then not known to be what the worktree has now
     */
    @Suppress("NoRawJson")
    private fun ingest(worktree: Worktree, build: String, out: Path, started: Instant, before: List<String>): String? {
        val root = worktree.root
        val now = clock()
        val projects =
            out.listDirectoryEntries("*.json").mapNotNull { parseObject(it.readText()) }.map { project ->
                val script = ProjectReport.of(project).script
                JsonObject(
                    project +
                        mapOf(
                            "scriptHash" to JsonPrimitive(script?.let { disk.identity(listOf(root.resolve(it))) } ?: NO_SCRIPT),
                            "synced" to JsonPrimitive(now.toEpochMilli())
                        )
                )
            }
        check(projects.isNotEmpty()) { "Gradle reported no projects" }
        val reported = projects.map(ProjectReport::of)
        val shared =
            runCatching { out.resolve(SHARED).listDirectoryEntries() }.getOrDefault(emptyList()).associate { section ->
                section.name to
                    runCatching { section.listDirectoryEntries("*.json") }
                        .getOrDefault(emptyList())
                        .mapNotNull { held -> parseObject(held.readText())?.let { held.name.removeSuffix(".json") to it } }
                        .toMap()
            }
        val follows = follows(root, build, reported, shared)
        val included = reported.firstOrNull { it.path == ":" }?.included.orEmpty()
        val files = checkNotNull(logicFiles(root, build, included)) { "git could not list the build logic" }
        val read = files + reported.mapNotNull { it.script } + catalogs(build)
        if (before.any { it !in files } || written(root, read, started)) {
            return null
        }
        val logic = logic(root, files, follows)
        val directory = store(worktree.repo.main, build).createDirectories()
        val file = directory.resolve("$logic.json")
        val fresh = reported.mapTo(mutableSetOf()) { it.dir to it.scriptHash }
        val stored = file.takeIf { it.exists() }?.let { current(StoredModel.read(it.readText())) }
        val earlier =
            stored
                ?.projects
                .orEmpty()
                .map { it to ProjectReport.of(it) }
                .filter { (_, report) -> Pair(report.dir, report.scriptHash) !in fresh }
                .groupBy { (_, report) -> report.dir }
                .values
                .flatMap { variants -> variants.sortedByDescending { (_, report) -> report.synced }.take(VARIANTS_KEPT - 1) }
        val kept = projects.zip(reported) + earlier
        val merged =
            (stored?.shared?.keys.orEmpty() + shared.keys).associateWith { section ->
                val parsers = roster.parsers.filter { it.id == section }
                val named = parsers.flatMap { parser -> kept.flatMap { (_, report) -> names(parser, report) } }.toSet()
                val entries = stored?.shared?.get(section).orEmpty() + shared[section].orEmpty()
                if (parsers.isEmpty()) entries else entries.filterKeys { it in named }
            }
        val model =
            StoredModel(
                MODEL_FORMAT,
                follows.map { StoredFollow(it.tool, it.version, it.catalog, it.key) },
                merged,
                kept.map { (project, _) -> project }
            )
        val written = directory.resolve("$logic.json.part")
        written.writeText(model.text())
        Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        directory
            .listDirectoryEntries("*.json")
            .filter {
                it != file && Duration.between(Files.getLastModifiedTime(it).toInstant(), now) > MODELS_KEPT
            }
            .forEach { it.deleteIfExists() }
        return "${reported.size} projects"
    }

    /** The ids of what a project's section for [parser] shares with other projects' sections. */
    private fun names(parser: SectionParser, project: ProjectReport): List<String> =
        project.sections[parser.id]?.let { section -> runCatching { parser.names(section) }.getOrNull() }.orEmpty()

    /**
     * For each version the analyzers say the projects run them with, the catalog key that pins it, when exactly one key that a
     * library of its groups refers to has that version. A model is for the versions those keys pin: it holds what Gradle
     * resolved with them.
     */
    private fun follows(root: Path, build: String, projects: List<ProjectReport>, shared: Map<String, Map<String, JsonObject>>): List<Follow> {
        val reader = WiringReader(roster.parsers)
        val held = reader.shared(shared).mapValues { it.value.values }
        val reported = Reported(projects.map { reader.project(build, it) }, held)
        val versions = roster.analyzers.flatMapTo(mutableSetOf()) { it.tooling.versions(reported) }
        val catalogs =
            catalogs(build)
                .filter { root.resolve(it).exists() }
                .map { catalog -> Toml.parse(root.resolve(catalog)).let { Triple(catalog, catalogVersions(it), catalogReferences(it)) } }
        return versions
            .mapNotNull { (tool, groups, version) ->
                catalogs.firstNotNullOfOrNull { (catalog, pinned, references) ->
                    val keys = references.filterKeys { it in groups }.values.flatten().distinct().filter { pinned[it] == version }
                    keys.singleOrNull()?.let { Follow(tool, version, catalog, it) }
                }
            }
            .distinctBy { listOf(it.tool, it.version, it.catalog, it.key) }
    }

    /** The version catalogs a build at [build] reads, relative to the checkout: its own and the checkout's. */
    private fun catalogs(build: String): List<String> =
        listOf(inBuild(build, CATALOG), CATALOG).distinct()

    private fun shown(build: String): String =
        build.ifEmpty { "." }

    private fun store(main: Path, build: String): Path =
        home.sync
            .resolve(
                "${main.name}-${sha256(main.toString()).take(REPO_HASH_LENGTH)}"
            )
            .resolve(if (build.isEmpty()) ROOT_BUILD else build.replace('/', '+'))
}

/**
 * The Gradle arguments for a sync: the sync [script], which loads [logic] and has each project report into [out], with paths
 * inside the checkout at [root] reported relative to it. A hash of the script and the logic is passed as well, so that Gradle
 * configures the build again for another version of them.
 */
internal fun syncArguments(script: Path, logic: List<Path>, out: Path, root: Path): List<String> =
    listOf(
        "-I",
        script.toString(),
        TASK,
        "-Dentangler.classpath=${logic.joinToString(File.pathSeparator)}",
        "-Dentangler.out=$out",
        "-Dentangler.root=$root",
        "-Dentangler.stamp=${(listOf(script) + logic).joinToString("") { if (it.exists()) sha256(it) else "" }}"
    )

/** Runs Gradle for a sync. */
internal fun interface SyncRunner {
    /**
     * Runs [command] in [directory] with what it prints going to [output], until it exits, [limit] has passed or [stop]
     * completes. A process still running then is ended with its descendants.
     *
     * @return how it exited, or [TIMED_OUT] when it was ended
     */
    fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int
}

/** Runs Gradle as a process of its own. */
internal object GradleProcess : SyncRunner {
    override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int {
        val builder =
            ProcessBuilder(command)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(NOTHING))
        builder.environment().putIfAbsent("JAVA_HOME", System.getProperty("java.home"))
        val process = builder.start()
        try {
            CompletableFuture.anyOf(process.onExit(), stop).get(limit.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
        }
        if (!process.isAlive) {
            return process.exitValue()
        }
        process.descendants().forEach(ProcessHandle::destroyForcibly)
        process.destroyForcibly().waitFor()
        return TIMED_OUT
    }
}

internal const val WRAPPER = "gradlew"
private const val TASK = "entanglerModel"

/** The version catalog of a build, relative to the build. */
internal const val CATALOG = "gradle/libs.versions.toml"
private const val SYNC_LOG = "sync.log"

/** A file in Gradle's cache of fetched modules: its group and its version. */
private const val ROOT_BUILD = "root"
private val LOGIC = BUILD_SCRIPTS + SETTINGS + listOf("gradle.properties", "gradle/*.gradle", "gradle/*.gradle.kts", "buildSrc")

/** A line of a settings script that includes projects, and not one that includes a build. */
private val INCLUDE = Regex("""^\s*include[\s(]""")
private const val NAME_LENGTH = 16
private const val REPO_HASH_LENGTH = 8

/** How much model text may be kept parsed. A build of some 1,400 projects has a model of about ten megabytes, and a worktree reads up to two per build. */
private const val MODEL_CHARACTERS_KEPT = 64L * 1024 * 1024
private const val VARIANTS_KEPT = 3
private const val PLUGINS = "gradle"
private const val BUILD_SOURCES = "buildSrc"
private const val OUTPUTS = "build"
private const val MODEL_ENDING = ".json"
private val PLUGIN_ENDINGS = listOf(".gradle", ".gradle.kts", ".toml")
private val LOGIC_NAMES = BUILD_SCRIPTS + SETTINGS + "gradle.properties"
private val REST = Duration.ofMinutes(30)
private val FAILED_REST = Duration.ofHours(1)

/** How long a stored model that nothing synced, and a repository's models that nothing synced or read, are kept. */
internal val MODELS_KEPT: Duration = Duration.ofDays(14)
private val MARK_EVERY = Duration.ofDays(1)
private val SYNC_LIMIT = Duration.ofMinutes(20)
private const val OFFLINE = "offline mode"
private const val WENT_WRONG = "* What went wrong:"
private const val TRY = "* Try:"
private const val FAILURE_LENGTH = 1_200

/** Names how a stored model is laid out. */
private const val MODEL_FORMAT = 3
