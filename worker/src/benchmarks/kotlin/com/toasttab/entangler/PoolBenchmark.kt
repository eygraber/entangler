package com.toasttab.entangler

import com.toasttab.entangler.engine.Pool
import com.toasttab.entangler.engine.URGENT
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.Threads
import java.util.concurrent.CompletableFuture

private const val THREADS = 24
private const val SESSIONS = 10

/** What the pool adds to a job: handing it to a thread and getting the answer back. */
@State(Scope.Benchmark)
class PoolBenchmark {
    private val pool = Pool("bench", THREADS) { _, _ -> }

    @Benchmark
    fun oneJob(): Int =
        submit(null).get()

    /** Four jobs at once, two of them in lanes, as one file check submits them. */
    @Benchmark
    fun oneCheck(): Int =
        listOf(submit("lint"), submit("detekt"), submit(null), submit(null)).sumOf { it.get() }

    /** As ten sessions each submit a check at once, all contending for the same two lanes. */
    @Benchmark
    @Threads(SESSIONS)
    fun oneCheckTenThreads(): Int =
        listOf(submit("lint"), submit("detekt"), submit(null), submit(null)).sumOf { it.get() }

    private fun submit(lane: String?): CompletableFuture<Int> {
        val done = CompletableFuture<Int>()
        pool.submit(URGENT, lane) { done.complete(1) }
        return done
    }
}
