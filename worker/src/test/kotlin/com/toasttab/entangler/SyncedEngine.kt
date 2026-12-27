package com.toasttab.entangler

import com.toasttab.entangler.engine.Baselines
import com.toasttab.entangler.engine.Host
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.name

/** What the analyzers need from a worker whose state is under [home], once it has synced [worktree], with the bridges this build built. */
internal fun hostOver(home: Home, worktree: Worktree): Host {
    home.bridges.createDirectories()
    System.getProperty("entangler.bridges").split(File.pathSeparator).map(Path::of).forEach {
        Files.createSymbolicLink(home.bridges.resolve(it.name), it)
    }
    val disk = Disk(Duration.ZERO, UNUSED, ::monotonic)
    val toolchain = Toolchain(Duration.ZERO)
    val wirings = Wirings(home, disk, toolchain, Runnable::run) {}
    wirings.sync(worktree)
    return Host(
        home,
        Settings(home, emptyMap()),
        toolchain,
        wirings,
        ModuleModels(Duration.ZERO, Duration.ZERO, Runnable::run, wirings::preferred, wirings::of),
        Baselines(home.scratch, disk),
        Shadows(home.scratch, disk, Duration.ofMinutes(30), ::monotonic),
        disk
    )
}

/** What the analyzers need from a worker with a home of its own, once it has synced [worktree]. */
internal fun hostOf(worktree: Worktree): Host {
    val home = homeAt(Files.createTempDirectory("home").toRealPath().resolve("tool"))
    listOf(home.logs, home.scratch).forEach { it.createDirectories() }
    return hostOver(home, worktree)
}

/**
 * What the analyzers need from a worker, over a [SyncedRepository] synced with [rootProject] and [app] as its projects' reports
 * and [states] as the Spotless steps they name.
 */
internal class SyncedEngine(
    rootProject: String,
    app: String,
    states: Map<String, String> = emptyMap()
) {
    val synced = SyncedRepository()
    val host: Host

    init {
        synced.report(synced.main, rootProject, app, states)
        host = hostOver(synced.home, synced.worktree)
    }

    fun target(relPath: String, content: String): Target =
        Target(synced.worktree, relPath, content)
}
