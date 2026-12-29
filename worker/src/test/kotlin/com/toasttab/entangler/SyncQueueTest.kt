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
import com.toasttab.entangler.harness.await
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Wirings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val SOURCE = "app/src/main/kotlin/A.kt"
private const val OTHER_SOURCE = "app/src/main/kotlin/B.kt"
private const val OUT = "-Dentangler.out="

/** Later than anything a test writes, so that only a file a test dates after it was written since a sync began. */
private val START = Instant.parse("2100-01-01T00:00:00Z")

/**
 * Stands in for Gradle. Each run says it has [begun] and then waits to be let [finish], which has it report what is in
 * `reported` of the checkout, or to be stopped, which it reports the same after, as a Gradle that ended at that moment would.
 */
private class Held : SyncRunner {
    private val begun = Semaphore(0)
    val runs = AtomicInteger()
    val stopped = AtomicInteger()
    val commands = CopyOnWriteArrayList<List<String>>()

    @Volatile
    private var gate = CompletableFuture<Unit>()

    /** Waits for the next run to begin. */
    fun awaitRun() {
        assertThat(begun.tryAcquire(2, TimeUnit.MINUTES)).isTrue()
    }

    fun finish() {
        gate.complete(Unit)
    }

    @OptIn(ExperimentalPathApi::class)
    override fun run(command: List<String>, directory: Path, output: Path, limit: Duration, stop: CompletableFuture<Unit>): Int {
        gate = CompletableFuture()
        commands += command
        runs.incrementAndGet()
        begun.release()
        CompletableFuture.anyOf(gate, stop).get()
        if (stop.isDone) {
            stopped.incrementAndGet()
        }
        val out = Path.of(command.first { it.startsWith(OUT) }.removePrefix(OUT))
        directory.resolve("reported").copyToRecursively(out, followLinks = false, overwrite = true)
        return 0
    }
}

/** A repository whose syncs a test holds, with the worker's view of it, its clock and its log. */
private class Queued {
    val synced = SyncedRepository()
    val gradle = Held()
    val log = CopyOnWriteArrayList<String>()

    @Volatile
    var now: Instant = START
    val wirings: Wirings = synced.wirings(gradle, { now }, log::add)

    fun need(relPath: String = SOURCE) {
        wirings.need(synced.worktree, relPath)
    }

    /** Lets the sync that runs finish, and waits until none runs or waits. */
    fun finishAll() {
        gradle.finish()
        await { wirings.underWay() == 0 }
    }

    fun asked(): Int =
        log.count { " asked for: " in it }
}

class SyncQueueTest {
    @Test
    fun `a sync runs Gradle without its build cache, quietly and with no build scan`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()
        queued.finishAll()

        assertThat(queued.gradle.commands.first()).containsAtLeast("--no-build-cache", "--no-scan", "--console=plain", "-q")
    }

    @Test
    fun `what tells a build's syncing from every other is the same while its sync waits to begin and once it runs`() {
        val queued = Queued()
        val other = linkedTo(queued.synced.main)
        queued.synced.report(other.root, "9.5.1")
        other.root.resolve("settings.gradle").writeText("include ':app'\n// another build logic\n")
        queued.wirings.need(other, SOURCE)
        queued.gradle.awaitRun()
        queued.need()

        val waiting = queued.wirings.syncing(queued.synced.worktree, SOURCE)!!.pending
        queued.now = START.plusSeconds(60)
        queued.gradle.finish()
        queued.gradle.awaitRun()
        val running = queued.wirings.syncing(queued.synced.worktree, SOURCE)!!.pending
        queued.finishAll()

        assertThat(running).isSameInstanceAs(waiting)
        assertThat(queued.wirings.syncing(queued.synced.worktree, SOURCE)).isNull()
    }

    @Test
    fun `asking while a sync waits to begin adds nothing`() {
        val queued = Queued()
        val other = linkedTo(queued.synced.main)
        queued.synced.report(other.root, "9.5.1")
        queued.wirings.need(other, SOURCE)
        queued.gradle.awaitRun()

        repeat(3) { queued.need() }
        queued.need(OTHER_SOURCE)

        assertThat(queued.wirings.underWay()).isEqualTo(2)
        assertThat(queued.asked()).isEqualTo(2)
        queued.gradle.finish()
        queued.gradle.awaitRun()
        queued.finishAll()
        assertThat(queued.gradle.runs.get()).isEqualTo(2)
    }

    @Test
    fun `a sync that waits reads the files as they are when it begins`() {
        val queued = Queued()
        val other = linkedTo(queued.synced.main)
        queued.synced.report(other.root, "9.5.1")
        queued.wirings.need(other, SOURCE)
        queued.gradle.awaitRun()
        queued.need()

        queued.synced.main.resolve("app/build.gradle").writeText("// changed while the sync waited\n")
        queued.need()
        queued.gradle.finish()
        queued.gradle.awaitRun()
        queued.need()
        queued.finishAll()

        assertThat(queued.gradle.stopped.get()).isEqualTo(0)
        assertThat(queued.gradle.runs.get()).isEqualTo(2)
        assertThat(queued.wirings.outdated(queued.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `asking while a sync runs for what it is reading starts no other`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()

        repeat(3) { queued.need() }
        queued.need(OTHER_SOURCE)
        queued.finishAll()

        assertThat(queued.gradle.runs.get()).isEqualTo(1)
        assertThat(queued.gradle.stopped.get()).isEqualTo(0)
        assertThat(queued.synced.models()).hasSize(1)
    }

    @Test
    fun `a sync whose build script changes while it runs is stopped with nothing stored, and exactly one follows however often it is asked for`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()

        queued.synced.main.resolve("app/build.gradle").writeText("// changed while the sync ran\n")
        repeat(3) { queued.need() }
        queued.gradle.awaitRun()

        assertThat(queued.gradle.stopped.get()).isEqualTo(1)
        assertThat(queued.synced.models()).isEmpty()
        assertThat(queued.log.filter { " is stopped: " in it }).hasSize(1)
        assertThat(queued.log.single { " so the sync was stopped and nothing was stored" in it }).isNotEmpty()
        assertThat(queued.wirings.underWay()).isEqualTo(1)
        queued.finishAll()
        assertThat(queued.gradle.runs.get()).isEqualTo(2)
        assertThat(queued.asked()).isEqualTo(2)
        assertThat(queued.synced.models()).hasSize(1)
        assertThat(queued.wirings.outdated(queued.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `a sync is stopped when a version catalog or a file of the build logic is written while it runs`() {
        for (written in listOf("gradle/libs.versions.toml", "build.gradle")) {
            val queued = Queued()
            queued.need()
            queued.gradle.awaitRun()

            Files.setLastModifiedTime(queued.synced.main.resolve(written), FileTime.from(START.plusSeconds(1)))
            queued.now = START.plusSeconds(2)
            queued.need()
            queued.gradle.awaitRun()

            assertThat(queued.gradle.stopped.get()).isEqualTo(1)
            assertThat(queued.synced.models()).isEmpty()
            queued.finishAll()
            assertThat(queued.gradle.runs.get()).isEqualTo(2)
            assertThat(queued.synced.models()).hasSize(1)
        }
    }

    @Test
    fun `the sync that follows a stopped one is stopped in its turn, and is followed by one more`() {
        val queued = Queued()
        val script = queued.synced.main.resolve("app/build.gradle")
        queued.need()
        queued.gradle.awaitRun()
        script.writeText("// changed once\n")
        queued.need()
        queued.gradle.awaitRun()

        script.writeText("// changed twice\n")
        repeat(2) { queued.need() }
        queued.gradle.awaitRun()
        queued.finishAll()

        assertThat(queued.gradle.stopped.get()).isEqualTo(2)
        assertThat(queued.gradle.runs.get()).isEqualTo(3)
        assertThat(queued.synced.models()).hasSize(1)
    }

    @Test
    fun `those who wait for a build wait through the sync that follows a stopped one`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()
        queued.synced.main.resolve("app/build.gradle").writeText("// changed while the sync ran\n")
        queued.need()
        queued.gradle.awaitRun()
        val settled = CompletableFuture.supplyAsync { queued.wirings.settle(queued.synced.worktree, SOURCE, Duration.ofMinutes(2)) }

        queued.gradle.finish()

        assertThat(settled.get()).isTrue()
        assertThat(queued.wirings.outdated(queued.synced.worktree, SOURCE)).isEmpty()
    }

    @Test
    fun `how long a sync has run is told by the clock, from when it began`() {
        val queued = Queued()
        queued.need()
        queued.gradle.awaitRun()

        queued.now = START.plusSeconds(90)

        assertThat(queued.wirings.syncing(queued.synced.worktree, SOURCE)!!.elapsed).isEqualTo(Duration.ofSeconds(90))
        queued.finishAll()
    }

    @Test
    fun `Gradle that is stopped is ended with the processes it started`(@TempDir directory: Path) {
        val child = directory.resolve("child")
        val stop = CompletableFuture<Unit>()
        val command = listOf("sh", "-c", "sleep 600 & echo $! > child.part; mv child.part child; wait")
        val exit =
            CompletableFuture.supplyAsync {
                GradleProcess.run(command, directory, directory.resolve("printed"), Duration.ofMinutes(10), stop)
            }
        await { child.exists() }
        val started = ProcessHandle.of(child.readText().trim().toLong()).get()

        stop.complete(Unit)

        assertThat(exit.get()).isEqualTo(TIMED_OUT)
        await { !started.isAlive }
    }
}
