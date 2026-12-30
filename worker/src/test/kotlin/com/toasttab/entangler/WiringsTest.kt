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

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.detekt.detekt
import com.toasttab.entangler.analyzer.spotless.state
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val FETCHED_LIB = "/cache/modules-2/files-2.1/com.diffplug.spotless/spotless-lib/4.12.0/0a1b/spotless-lib-4.12.0.jar"
private const val SOURCE = "app/src/main/kotlin/A.kt"
private val SYNC_LIMIT = Duration.ofMinutes(2)
private const val APP = """{"path": ":app", "dir": "app", "script": "app/build.gradle"}"""
private const val STATE = """{"bytes": "AAEC", "local": [], "fetched": ["$FETCHED_LIB"]}"""
private const val FORMATTED_ROOT =
    """{"path": ":", "dir": "", "script": "build.gradle", "sections": {"spotless": {"lib": ["$FETCHED_LIB"], "formats": [
  {"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["src/**/*.kt"]}], "steps": [{"name": "ktlint", "state": "held"}]}
]}}}"""

private const val BUF_ROOT =
    """{"path": ":", "dir": "", "script": "build.gradle", "sections": {"buf": {"dir": "", "modules": [],
  "exe": "/cache/modules-2/files-2.1/build.buf/buf/1.71.0/0a1b/buf-1.71.0-osx-aarch_64.exe"}}}"""

class WiringsTest {
    @Test
    fun `a sync stores what the projects reported and the worktree answers from it`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()

        val result = wirings.sync(synced.worktree)

        assertThat(result).startsWith(".: 2 projects in ")
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
        assertThat(synced.models().size).isEqualTo(1)
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `a worker that reads a repository's stored models writes there which checkout uses them, and again once a day has passed`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        val marker = synced.models().single().parent.parent.resolve(CHECKOUT)
        var now = Instant.parse("2026-12-27T12:00:00Z")
        val wirings = synced.wirings(GradleProcess, { now }) {}
        Files.deleteIfExists(marker)

        wirings.sync(synced.worktree)
        val first = marker.readText()
        Files.delete(marker)
        now += Duration.ofHours(23)
        wirings.sync(synced.worktree)
        val within = marker.exists()
        now += Duration.ofHours(2)
        wirings.sync(synced.worktree)

        assertThat(first).isEqualTo(synced.main.toString())
        assertThat(within).isFalse()
        assertThat(marker.readText()).isEqualTo(synced.main.toString())
    }

    @Test
    fun `a worker that could not write which checkout uses a repository's stored models writes it the next time it reads them`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        val marker = synced.models().single().parent.parent.resolve(CHECKOUT)
        val wirings = synced.wirings(GradleProcess, { Instant.parse("2026-12-27T12:00:00Z") }) {}
        Files.deleteIfExists(marker)
        marker.createDirectories()

        wirings.sync(synced.worktree)
        val unwritten = marker.isDirectory()
        Files.delete(marker)
        wirings.sync(synced.worktree)

        assertThat(unwritten).isTrue()
        assertThat(marker.readText()).isEqualTo(synced.main.toString())
    }

    @Test
    fun `a sync that Gradle cannot do offline is run again with the network`() {
        val synced = SyncedRepository()
        val offline = CopyOnWriteArrayList<Boolean>()
        val wirings =
            synced.wirings(
                { command, directory, output, limit, stop ->
                    offline += "--offline" in command
                    if ("--offline" in command) {
                        output.writeText("No cached version of com.example:rules:1.0 available for offline mode.\n")
                        1
                    } else {
                        GradleProcess.run(command, directory, output, limit, stop)
                    }
                },
                Instant::now,
            ) {}

        val result = wirings.sync(synced.worktree)

        assertThat(result).startsWith(".: 2 projects in ")
        assertThat(offline).containsExactly(true, false).inOrder()
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
    }

    @Test
    fun `a sync whose Gradle fails for another reason than being offline is not run again, and says where its output is`() {
        val synced = SyncedRepository()
        val runs = CopyOnWriteArrayList<List<String>>()
        val wirings =
            synced.wirings(
                { command, _, output, _, _ ->
                    runs += command
                    output.writeText("FAILURE: Build failed with an exception.\n")
                    1
                },
                Instant::now,
            ) {}

        val result = wirings.sync(synced.worktree)

        assertThat(result).startsWith(".: Gradle exit 1, see ${synced.home.logs.resolve("sync.log")} in ")
        assertThat(runs).hasSize(1)
        assertThat(synced.models()).isEmpty()
    }

    @Test
    fun `a sync whose Gradle cannot be started says what failed and stores nothing`() {
        val synced = SyncedRepository()
        val log = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings({ _, _, _, _, _ -> throw IOException("cannot run gradlew") }, Instant::now, log::add)

        val result = wirings.sync(synced.worktree)

        assertThat(result).startsWith(".: failed: java.io.IOException: cannot run gradlew in ")
        assertThat(log.single { it.startsWith("sync of ") }).contains("failed: java.io.IOException: cannot run gradlew")
        assertThat(synced.models()).isEmpty()
        assertThat(synced.agp(wirings)).isNull()
    }

    @Test
    fun `a Gradle that has not ended within its limit, or when its sync is stopped, is ended and said to have timed out`() {
        val directory = Files.createTempDirectory("gradle-process")
        val waits = listOf("/bin/sh", "-c", "read forever < /dev/zero")
        val stopped = CompletableFuture.completedFuture(Unit)

        val late = GradleProcess.run(waits, directory, directory.resolve("late.log"), Duration.ofMillis(1), CompletableFuture())
        val ended = GradleProcess.run(waits, directory, directory.resolve("stopped.log"), SYNC_LIMIT, stopped)
        val done =
            GradleProcess.run(
                listOf("/bin/sh", "-c", "echo done; exit 3"),
                directory,
                directory.resolve("done.log"),
                SYNC_LIMIT,
                CompletableFuture()
            )

        assertThat(late).isEqualTo(TIMED_OUT)
        assertThat(ended).isEqualTo(TIMED_OUT)
        assertThat(done).isEqualTo(3)
        assertThat(directory.resolve("done.log").readText()).isEqualTo("done\n")
    }

    @Test
    fun `nothing is synced before the first sync finishes`() {
        val synced = SyncedRepository()
        Files.delete(synced.main.resolve("gradlew"))

        assertThat(synced.agp(synced.wirings())).isNull()
        assertThat(synced.wirings().sync(synced.worktree)).isEqualTo("${synced.main} has no Gradle wrapper and settings script to sync\n")
    }

    @Test
    fun `another checkout with the same build logic answers without a sync of its own`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        val linked = synced.base.resolve("linked")
        synced.git("worktree", "add", "--quiet", "--detach", linked.toString())

        assertThat(synced.agp(synced.wirings(), Worktree(linked, Repo(synced.main, Unwatched)))).isEqualTo("9.5.1")
        assertThat(synced.runs(linked)).isEqualTo(0)
    }

    @Test
    fun `changed build logic answers from the last model, and a file that matters starts a sync`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("build.gradle").writeText("// root, changed\n")
        synced.report(synced.main, "9.6.0")
        val wirings = synced.wirings()

        assertThat(synced.agp(wirings)).isEqualTo("9.5.1")
        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(wirings.underWay()).isEqualTo(0)
        assertThat(synced.runs(synced.main)).isEqualTo(1)

        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(synced.models()).hasSize(2)
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.6.0")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `a changed file of the build logic is seen at once by the worker that had looked at the worktree, and starts a sync`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        assertThat(wirings.of(synced.worktree).unsynced).isEmpty()
        synced.main.resolve("gradle.properties").writeText("changed=true\n")
        synced.report(synced.main, "9.6.0")

        wirings.need(synced.worktree, "gradle.properties")
        wirings.settle(synced.worktree, "gradle.properties", SYNC_LIMIT)

        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `a change to the build logic that no session made is followed by a sync for the file that was needed`() {
        val synced = SyncedRepository()
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, SOURCE)
        synced.main.resolve("gradle.properties").writeText("changed=true\n")
        synced.report(synced.main, "9.6.0")

        val told = watching.change(synced.main.resolve("gradle.properties"))
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(told).isEqualTo(1)
        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `a look after a change that cannot read the build logic is logged, and the next change is followed by a sync all the same`() {
        val synced = SyncedRepository()
        val watching = FakeWatching()
        synced.watching = watching
        val log = CopyOnWriteArrayList<String>()
        val wirings = synced.wirings(GradleProcess, Instant::now, log::add)
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, SOURCE)
        val properties = synced.main.resolve("gradle.properties")
        properties.writeText("changed=true\n")
        synced.report(synced.main, "9.6.0")
        properties.toFile().setReadable(false)
        try {
            watching.change(properties)
        } finally {
            properties.toFile().setReadable(true)
        }
        val failed = log.filter { it.startsWith("look at ${synced.main} after a change failed: ") }

        watching.change(properties)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(failed.single()).contains("AccessDeniedException")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
    }

    @Test
    fun `the variants that the tasks a command asks for name are what the worktree's files are analyzed for from then on, each once`() {
        val synced = SyncedRepository()
        val variants = """{"lintRelease": ["release"], "lintDebug": ["debug", "release"]}"""
        val lint = """{"lint": {"agp": "9.5.1", "variants": $variants}}"""
        val app = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sections": $lint}"""
        synced.report(synced.main, """{"path": ":", "dir": "", "script": "build.gradle"}""", app, emptyMap())
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)

        wirings.prefer(synced.worktree, mapOf("lint" to setOf("lint")), listOf(SOURCE))
        val unnamed = wirings.preferred(synced.worktree)
        wirings.prefer(synced.worktree, mapOf("lintRelease" to setOf("lint")), listOf(SOURCE))
        wirings.prefer(synced.worktree, mapOf("lintDebug" to setOf("lint", "detekt")), listOf(SOURCE, "README.md"))

        assertThat(unnamed).isEmpty()
        assertThat(wirings.preferred(synced.worktree)).containsExactly("release", "debug").inOrder()
    }

    @Test
    fun `a change to the build logic is read at the next look, and starts no sync while no file was needed`() {
        val synced = SyncedRepository()
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        val before = wirings.of(synced.worktree)
        synced.main.resolve("gradle.properties").writeText("changed=true\n")
        val untold = wirings.of(synced.worktree)

        watching.change(synced.main.resolve("gradle.properties"))

        assertThat(untold).isSameInstanceAs(before)
        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(wirings.underWay()).isEqualTo(0)
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `a change beside the build logic leaves the look as it was`() {
        val synced = SyncedRepository()
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, SOURCE)
        val before = wirings.of(synced.worktree)
        synced.main.resolve("gradle.properties").writeText("changed=true\n")

        val told = watching.change(synced.main.resolve("README.md"))

        assertThat(told).isEqualTo(1)
        assertThat(wirings.of(synced.worktree)).isSameInstanceAs(before)
        assertThat(wirings.underWay()).isEqualTo(0)
    }

    @Test
    fun `changes that were lost have the build logic read again`() {
        val synced = SyncedRepository()
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.need(synced.worktree, SOURCE)
        synced.main.resolve("gradle.properties").writeText("changed=true\n")
        synced.report(synced.main, "9.6.0")

        watching.overflow()
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(synced.agp(wirings)).isEqualTo("9.6.0")
    }

    @Test
    fun `the directories of a worktree's builds, their script plugins and stored models are watched, and build sources as trees`() {
        val synced = SyncedRepository()
        val watching = FakeWatching()
        synced.watching = watching
        val wirings = synced.wirings()
        wirings.sync(synced.worktree)
        wirings.of(synced.worktree)
        val watch = watching.watches.single { synced.main in it.directories }

        assertThat(watch.directories).contains(synced.main.resolve("gradle"))
        assertThat(watch.directories.filter { it.startsWith(synced.home.sync) }).hasSize(1)
        assertThat(watch.trees).containsExactly(synced.main.resolve("buildSrc"))
        assertThat(watch.skip(synced.main.resolve("buildSrc/.gradle"))).isTrue()
        assertThat(watch.skip(synced.main.resolve("buildSrc/src/main/kotlin/build"))).isFalse()
    }

    @Test
    fun `a model an earlier worker stored in another layout is not read`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        val stored = synced.models().single()
        assertThat(stored.readText()).contains("\"format\":3")
        stored.writeText(stored.readText().replace("\"format\":3", "\"format\":2"))

        val wirings = synced.wirings()

        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(synced.agp(wirings)).isNull()
    }

    @Test
    fun `a model an earlier worker stored in another layout is read once for as long as it stays as it is`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        val stored = synced.models().single()
        val current = stored.readText()
        val written = stored.toFile().lastModified()
        stored.writeText(current.replace("\"format\":3", "\"format\":2"))
        stored.toFile().setLastModified(written)
        val wirings = synced.wirings()
        val earlier = wirings.describe(synced.worktree)
        stored.writeText(current)
        stored.toFile().setLastModified(written)

        assertThat(earlier.single()).contains("not synced")
        assertThat(wirings.describe(synced.worktree)).isEqualTo(earlier)
    }

    @Test
    fun `a sync keeps what it shares for a section the worker has no parser of`() {
        val synced = SyncedRepository()
        synced.main.resolve("reported/shared/sample").createDirectories().resolve("x.json").writeText("""{"kept": true}""")

        synced.wirings().sync(synced.worktree)
        synced.wirings().sync(synced.worktree)

        assertThat(synced.models().single().readText()).contains(""""sample":{"x":{"kept":true}}""")
    }

    @Test
    fun `a model read by another version of the sync's script or logic answers until the next sync, and is not taken for current`() {
        for (part in listOf(Home::syncScript, { home: Home -> home.syncLogic.resolve("sync.jar") })) {
            val synced = SyncedRepository()
            val file = part(synced.home)
            file.parent.createDirectories()
            file.writeText("reports one thing")
            synced.wirings().sync(synced.worktree)
            assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

            file.writeText("reports another")
            val wirings = synced.wirings()

            assertThat(synced.agp(wirings)).isEqualTo("9.5.1")
            assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        }
    }

    @Test
    fun `a build script changed again after its sync is synced again at once, and one left as it was synced is not`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()
        val script = synced.main.resolve("app/build.gradle")
        wirings.sync(synced.worktree)

        script.writeText("// changed once\n")
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
        wirings.need(synced.worktree, SOURCE)
        assertThat(wirings.underWay()).isEqualTo(0)
        assertThat(synced.runs(synced.main)).isEqualTo(2)

        script.writeText("// changed twice\n")
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        assertThat(synced.runs(synced.main)).isEqualTo(3)
    }

    @Test
    fun `what Gradle says went wrong in a failed sync is kept until what the sync read changes, and Gradle is not run again online`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)

        assertThat(wirings.sync(synced.worktree)).startsWith(".: Gradle exit 1, see ")
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(wirings.failure(synced.worktree, SOURCE)).isEqualTo("A problem occurred configuring project ':app'.\n> Not allowed here")
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(synced.home.logs.resolve("sync.log").readText()).contains("> Not allowed here")
        synced.main.resolve("app/build.gradle").writeText("// allowed\n")
        assertThat(wirings.failure(synced.worktree, SOURCE)).isNull()
    }

    @Test
    fun `waiting on a file's build ends when the sync under way of it does, and without one there is nothing to wait for`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()
        val go = synced.base.resolve("go")
        wirings.sync(synced.worktree)
        assertThat(wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)).isFalse()

        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN.replace("echo run", "while [ ! -e \"$go\" ]; do sleep 0.05; done; echo run"))
        synced.main.resolve("app/build.gradle").writeText("// changed\n")
        wirings.need(synced.worktree, SOURCE)

        assertThat(wirings.syncing(synced.worktree, SOURCE)).isNotNull()
        go.writeText("")
        assertThat(wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)).isTrue()
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(wirings.outdated(synced.worktree, SOURCE)).isEmpty()
        assertThat(wirings.syncing(synced.worktree, SOURCE)).isNull()
    }

    @Test
    fun `looking at a checkout that was never synced starts no sync, and a file that matters does`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()

        assertThat(synced.agp(wirings)).isNull()
        assertThat(wirings.describe(synced.worktree)).containsExactly(".: not synced")
        assertThat(wirings.underWay()).isEqualTo(0)
        assertThat(synced.runs(synced.main)).isEqualTo(0)

        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(synced.models()).hasSize(1)
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `a project synced with two build scripts answers with the one the worktree has`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        synced.report(synced.main, "9.6.0")
        synced.wirings().sync(synced.worktree)

        assertThat(synced.agp(synced.wirings())).isEqualTo("9.6.0")
        synced.main.resolve("app/build.gradle").writeText("// app\n")
        assertThat(synced.agp(synced.wirings())).isEqualTo("9.5.1")
        assertThat(synced.models().size).isEqualTo(1)
    }

    @Test
    fun `a model is for the analyzer version the catalog pinned, whose jars it holds, so another version is not synced yet`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG.replace("2.0.0", "2.1.0"))
        val wirings = synced.wirings()

        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(wirings.of(synced.worktree).at("")!!.detekt!!.version).isEqualTo("2.0.0")
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `a sync stores the Spotless steps its projects name, and none that no project names`() {
        val synced = SyncedRepository()
        synced.report(synced.main, FORMATTED_ROOT, APP, mapOf("held" to STATE, "unnamed" to STATE))

        synced.wirings().sync(synced.worktree)
        val wiring = synced.wirings().of(synced.worktree)

        assertThat(wiring.state("held")!!.fetched).containsExactly(FETCHED_LIB)
        assertThat(wiring.state("unnamed")).isNull()
    }

    @Test
    fun `a model is for the versions the catalog pinned for what Spotless loaded, so another version is not synced yet`() {
        val synced = SyncedRepository()
        synced.report(synced.main, FORMATTED_ROOT, APP, mapOf("held" to STATE))
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG.replace("4.12.0", "4.13.0"))
        val wirings = synced.wirings()

        assertThat(wirings.of(synced.worktree).unsynced).containsExactly("")
        assertThat(wirings.of(synced.worktree).state("held")).isNotNull()
    }

    @Test
    fun `a model is for the version the catalog pinned for the buf executable, so another version is not synced yet`() {
        val synced = SyncedRepository()
        val catalog =
            SYNCED_CATALOG.replace("[libraries]", "buf = \"1.71.0\"\n\n[libraries]") +
                "buf = { module = \"build.buf:buf\", version.ref = \"buf\" }\n"
        synced.main.resolve("gradle/libs.versions.toml").writeText(catalog)
        synced.report(synced.main, BUF_ROOT, APP, emptyMap())
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("gradle/libs.versions.toml").writeText(catalog.replace("1.71.0", "1.76.0"))

        assertThat(synced.wirings().of(synced.worktree).unsynced).containsExactly("")
    }

    @Test
    fun `staging or committing a change to the build logic leaves it the same build logic`() {
        val synced = SyncedRepository()
        synced.main.resolve("build.gradle").writeText("// root, changed\n")
        synced.wirings().sync(synced.worktree)

        synced.git("add", "build.gradle")
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()
        synced.git("commit", "--quiet", "-m", "changed")

        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()
        assertThat(synced.models().size).isEqualTo(1)
    }

    @Test
    fun `an untracked file of the build logic counts by its content, whatever its name, and a repository inside it is passed over`() {
        val synced = SyncedRepository()
        val added = synced.main.resolve("buildSrc/sp ace").createDirectories().resolve("\u00fc.kt")
        added.writeText("class First\n")
        git(synced.main.resolve("buildSrc/nested").createDirectories(), listOf("init", "--quiet"))
        synced.main.resolve("buildSrc/nested/Inside.kt").writeText("class Inside\n")
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        added.writeText("class Second\n")

        assertThat(synced.wirings().of(synced.worktree).unsynced).containsExactly("")
    }

    @Test
    fun `a build included from outside the checkout does not stand in the way of telling the build logic apart`() {
        val synced = SyncedRepository()
        synced.report(
            synced.main,
            """{"path": ":", "dir": "", "script": "build.gradle", "included": ["/elsewhere/conventions"]}""",
            APP,
            emptyMap()
        )
        synced.wirings().sync(synced.worktree)
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("build.gradle").writeText("// root, changed\n")

        assertThat(synced.wirings().of(synced.worktree).unsynced).containsExactly("")
    }

    @Test
    fun `a sync during which a build script is written stores nothing, and the next file that matters starts another`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()
        val edits = "sleep 0.05\necho '// written while Gradle ran' >> \"\$here/app/build.gradle\"\n"
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN + edits)

        assertThat(wirings.sync(synced.worktree)).startsWith(".: a build file changed during the sync, so nothing was stored in ")
        assertThat(synced.models()).isEmpty()

        standIn(synced.main)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        assertThat(synced.models()).hasSize(1)
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `a sync during which a file of the build logic is deleted stores nothing`() {
        val synced = SyncedRepository()
        synced.main.resolve("gradle/extra.gradle").writeText("// extra\n")
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN + "rm \"\$here/gradle/extra.gradle\"\n")

        assertThat(synced.wirings().sync(synced.worktree)).startsWith(".: a build file changed during the sync, so nothing was stored in ")
        assertThat(synced.models()).isEmpty()
    }

    @Test
    fun `a sync during which a version catalog is written stores nothing`() {
        val synced = SyncedRepository()
        val edits = "sleep 0.05\necho '# written while Gradle ran' >> \"\$here/gradle/libs.versions.toml\"\n"
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN + edits)

        assertThat(synced.wirings().sync(synced.worktree)).startsWith(".: a build file changed during the sync, so nothing was stored in ")
        assertThat(synced.models()).isEmpty()
    }

    @Test
    fun `a settings script is part of the build logic, except for the projects it includes`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)

        synced.main.resolve("settings.gradle").writeText("include ':app'\ninclude(':added')\n")
        assertThat(synced.wirings().of(synced.worktree).unsynced).isEmpty()

        synced.main.resolve("settings.gradle").writeText("includeBuild 'tools'\ninclude ':app'\n")
        assertThat(synced.wirings().of(synced.worktree).unsynced).containsExactly("")
    }

    @Test
    fun `files that matter at the same moment start one sync`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()
        wirings.of(synced.worktree)
        val together = CountDownLatch(1)
        val asking =
            (1..16).map {
                Thread.ofPlatform().start {
                    together.await()
                    wirings.need(synced.worktree, SOURCE)
                }
            }

        together.countDown()
        asking.forEach { it.join() }
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)

        assertThat(wirings.underWay()).isEqualTo(0)
        assertThat(synced.models()).hasSize(1)
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `a build with its own wrapper is left alone`() {
        val synced = SyncedRepository()
        val nested = synced.main.resolve("other").createDirectories()
        nested.resolve("settings.gradle").writeText("")
        nested.resolve("gradlew").writeText(GRADLE_STAND_IN)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "nested")

        assertThat(synced.wirings().describe(synced.worktree).map { it.substringBefore(':') }).containsExactly(".")
    }
}
