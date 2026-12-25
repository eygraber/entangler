package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Analyzer
import com.toasttab.entangler.engine.Outcome
import com.toasttab.entangler.engine.Plan
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.engine.Verdict
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val WARM_UP_RUNS = 3

/** Counts its runs. A run on content with `boom` in it throws, and one on content with `wait` in it does not end before [release]. */
private class Counting : Analyzer {
    val runs = AtomicInteger()
    val release = CountDownLatch(1)
    override val id = "counting"

    override fun plan(target: Target): Plan =
        Plan.Run("fingerprint", null, null) {
            runs.incrementAndGet()
            Thread.sleep(Duration.ofMillis(2))
            if ("wait" in target.content) {
                release.await()
            }
            check("boom" !in target.content) { "boom" }
            Verdict(Outcome.OK, emptyList())
        }
}

class SchedulerTest {
    private val directory = Files.createTempDirectory("scheduler")
    private val worktree = Worktree(directory, Repo(directory))
    private val stats = Stats(Journal(directory, "stats"), InstantSource.system()) { _, _ -> }
    private val counting = Counting()
    private val noted = ConcurrentLinkedQueue<String>()

    private fun scheduler(warmUpRuns: Int, onError: (String, Throwable) -> Unit): Scheduler =
        Scheduler(listOf(counting), ResultCache(10), warmUpRuns, stats, SessionHistory(Duration.ofMinutes(1), InstantSource.system()), onError)

    private fun target(content: String, relPath: String = "src/A.kt"): Target =
        Target(worktree, relPath, content)

    @Test
    fun `content is analyzed once, and asking again gets the result as kept`() {
        val scheduler = scheduler(0) { _, _ -> }

        val first = scheduler.submit(target("class A")).getValue("counting").join()
        val second = scheduler.submit(target("class A")).getValue("counting").join()

        assertThat(counting.runs.get()).isEqualTo(1)
        assertThat(first.cached).isFalse()
        assertThat(second.cached).isTrue()
    }

    @Test
    fun `a run that throws is a failure that took its time, is noted, and is not kept`() {
        val scheduler = scheduler(0) { where, failure -> noted += "$where: ${failure.message}" }

        val failed = scheduler.submit(target("boom")).getValue("counting").join()
        scheduler.submit(target("boom")).getValue("counting").join()

        assertThat(failed.outcome).isEqualTo(Outcome.FAILED)
        assertThat(failed.note).contains("boom")
        assertThat(failed.took).isGreaterThan(Duration.ofMillis(1))
        assertThat(noted).contains("counting on src/A.kt: boom")
        assertThat(counting.runs.get()).isEqualTo(2)
    }

    @Test
    fun `a run finishes even when its failure cannot be noted`() {
        val scheduler = scheduler(0) { _, _ -> error("the log is gone") }

        val failed = scheduler.submit(target("boom")).getValue("counting").get(10, TimeUnit.SECONDS)

        assertThat(failed.outcome).isEqualTo(Outcome.FAILED)
        await { scheduler.underWay() == 0 }
    }

    @Test
    fun `a run that has not ended is named once it has taken longer than a limit`() {
        val scheduler = scheduler(0) { _, _ -> }
        val hung = scheduler.submit(target("wait")).getValue("counting")

        await { scheduler.stalled(Duration.ofMillis(50)) != null }
        assertThat(scheduler.stalled(Duration.ofMillis(50))).isEqualTo("counting on src/A.kt")
        assertThat(scheduler.stalled(Duration.ofMinutes(5))).isNull()

        counting.release.countDown()
        hung.join()
        await { scheduler.underWay() == 0 }
        assertThat(scheduler.stalled(Duration.ZERO)).isNull()
    }

    @Test
    fun `the repeats of a first run are not one long run`() {
        val scheduler = scheduler(300) { _, _ -> }
        val limit = Duration.ofMillis(400)
        var stalled: String? = null

        scheduler.submit(target("class A")).getValue("counting").join()
        while (scheduler.underWay() > 0) {
            stalled = stalled ?: scheduler.stalled(limit)
            Thread.sleep(Duration.ofMillis(5))
        }

        assertThat(counting.runs.get()).isEqualTo(301)
        assertThat(stalled).isNull()
    }

    @Test
    fun `a first run that fails is not repeated, and the first that comes out whole is`() {
        val scheduler = scheduler(WARM_UP_RUNS) { _, _ -> }

        scheduler.submit(target("boom")).getValue("counting").join()
        await { scheduler.underWay() == 0 }
        assertThat(counting.runs.get()).isEqualTo(1)

        scheduler.submit(target("class A")).getValue("counting").join()
        await { scheduler.underWay() == 0 }
        assertThat(counting.runs.get()).isEqualTo(2 + WARM_UP_RUNS)
    }

    @Test
    fun `an analyzer's first run on a Kotlin file is repeated, and its later runs are not`() {
        val scheduler = scheduler(WARM_UP_RUNS) { _, _ -> }

        scheduler.submit(target("[versions]", "gradle/libs.versions.toml")).getValue("counting").join()
        await { scheduler.underWay() == 0 }
        assertThat(counting.runs.get()).isEqualTo(1)

        scheduler.submit(target("class A")).getValue("counting").join()
        await { scheduler.underWay() == 0 }
        assertThat(counting.runs.get()).isEqualTo(2 + WARM_UP_RUNS)

        scheduler.submit(target("class B", "src/B.kt")).getValue("counting").join()
        await { scheduler.underWay() == 0 }
        assertThat(counting.runs.get()).isEqualTo(3 + WARM_UP_RUNS)
    }
}
