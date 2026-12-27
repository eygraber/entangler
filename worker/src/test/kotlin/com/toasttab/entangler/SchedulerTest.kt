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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val WARM_UP_RUNS = 3

/** How long each run of [Counting] takes, by the scheduler's clock. */
private val RUN = Duration.ofMillis(2)
private val LIMIT = Duration.ofMillis(50)

/**
 * Counts its runs, each of which calls [during]. A run on content with `boom` in it throws, and one on content with `wait` in it
 * says that it has [entered] and does not end before [release].
 */
private class Counting : Analyzer {
    val runs = AtomicInteger()
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)

    @Volatile
    var during: () -> Unit = {}
    override val id = "counting"

    override fun plan(target: Target): Plan =
        Plan.Run("fingerprint", null) {
            runs.incrementAndGet()
            during()
            if ("wait" in target.content) {
                entered.countDown()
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
    private val clock = AtomicReference(Duration.ZERO)
    private val counting = Counting().also { it.during = ::pass }
    private val noted = ConcurrentLinkedQueue<String>()

    private fun pass() {
        clock.updateAndGet { it + RUN }
    }

    private fun scheduler(warmUpRuns: Int, onError: (String, Throwable) -> Unit): Scheduler =
        Scheduler(
            listOf(counting),
            ResultCache(10),
            warmUpRuns,
            stats,
            SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            clock::get,
            onError,
        )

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

        assertThat(failed.verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(failed.verdict.note).contains("boom")
        assertThat(failed.took).isEqualTo(RUN)
        assertThat(noted).contains("counting on src/A.kt: boom")
        assertThat(counting.runs.get()).isEqualTo(2)
    }

    @Test
    fun `a run finishes even when its failure cannot be noted`() {
        val scheduler = scheduler(0) { _, _ -> error("the log is gone") }

        val failed = scheduler.submit(target("boom")).getValue("counting").join()
        scheduler.settle()

        assertThat(failed.verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(scheduler.underWay()).isEqualTo(0)
    }

    @Test
    fun `a run that has not ended is named once it has taken longer than a limit`() {
        val scheduler = scheduler(0) { _, _ -> }
        val hung = scheduler.submit(target("wait")).getValue("counting")
        counting.entered.await()

        assertThat(scheduler.stalled(LIMIT)).isNull()
        clock.updateAndGet { it + LIMIT }
        assertThat(scheduler.stalled(LIMIT)).isEqualTo("counting on src/A.kt")
        assertThat(scheduler.stalled(Duration.ofMinutes(5))).isNull()

        counting.release.countDown()
        hung.join()
        scheduler.settle()
        assertThat(scheduler.stalled(Duration.ZERO)).isNull()
    }

    @Test
    fun `the repeats of a first run are not one long run`() {
        val scheduler = scheduler(WARM_UP_RUNS) { _, _ -> }
        val limit = RUN.multipliedBy(2)
        val stalled = ConcurrentLinkedQueue<String>()
        counting.during = {
            pass()
            scheduler.stalled(limit)?.let(stalled::add)
        }

        scheduler.submit(target("class A")).getValue("counting").join()
        scheduler.settle()

        assertThat(counting.runs.get()).isEqualTo(1 + WARM_UP_RUNS)
        assertThat(stalled).isEmpty()
    }

    @Test
    fun `a first run that fails is not repeated, and the first that comes out whole is`() {
        val scheduler = scheduler(WARM_UP_RUNS) { _, _ -> }

        scheduler.submit(target("boom")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(1)

        scheduler.submit(target("class A")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(2 + WARM_UP_RUNS)
    }

    @Test
    fun `an analyzer's first run on a Kotlin file is repeated, and its later runs are not`() {
        val scheduler = scheduler(WARM_UP_RUNS) { _, _ -> }

        scheduler.submit(target("[versions]", "gradle/libs.versions.toml")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(1)

        scheduler.submit(target("class A")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(2 + WARM_UP_RUNS)

        scheduler.submit(target("class B", "src/B.kt")).getValue("counting").join()
        scheduler.settle()
        assertThat(counting.runs.get()).isEqualTo(3 + WARM_UP_RUNS)
    }
}
