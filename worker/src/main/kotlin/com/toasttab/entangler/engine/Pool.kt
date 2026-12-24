package com.toasttab.entangler.engine

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Someone is waiting on the answer. */
internal const val URGENT = 0

/** Work started ahead of need, such as analyzing a file when the agent reads it. */
internal const val SPECULATIVE = 2

/**
 * A fixed set of threads that always takes the most urgent waiting job whose lane is free.
 *
 * A lane names something only one job may use at a time, such as a kept compiler session. Jobs in one lane never overlap. Jobs in
 * different lanes, and jobs without a lane, run side by side.
 */
internal class Pool(name: String, threads: Int, private val onError: (String, Throwable) -> Unit) {
    /** A submitted job. Its priority only ever becomes more urgent. */
    class Job(var priority: Int, val order: Long, val lane: String?, val body: () -> Unit)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val waiting = ArrayList<Job>()
    private val busy = HashSet<String>()
    private var submitted = 0L

    init {
        repeat(threads) { index ->
            Thread.ofPlatform().name("$name-${index + 1}").daemon(true).start(::serve)
        }
    }

    fun submit(priority: Int, lane: String?, body: () -> Unit): Job =
        lock.withLock {
            val job = Job(priority, submitted++, lane, body)
            waiting += job
            changed.signal()
            job
        }

    /** Makes [job] at least as urgent as [priority] if it has not started. */
    fun promote(job: Job, priority: Int) {
        lock.withLock {
            if (priority < job.priority) {
                job.priority = priority
            }
        }
    }

    /** How many jobs have not started. */
    fun backlog(): Int =
        lock.withLock { waiting.size }

    private fun serve() {
        while (true) {
            val job = take()
            try {
                job.body()
            } catch (failure: Throwable) {
                onError("pool job", failure)
            } finally {
                release(job)
            }
        }
    }

    private fun take(): Job =
        lock.withLock {
            var job = next()
            while (job == null) {
                changed.await()
                job = next()
            }
            waiting.remove(job)
            job.lane?.let(busy::add)
            job
        }

    private fun next(): Job? {
        var best: Job? = null
        for (job in waiting) {
            if ((job.lane == null || job.lane !in busy) && (best == null || URGENCY.compare(job, best) < 0)) {
                best = job
            }
        }
        return best
    }

    private fun release(job: Job) {
        val lane = job.lane ?: return
        lock.withLock {
            busy.remove(lane)
            changed.signal()
        }
    }
}

private val URGENCY = compareBy<Pool.Job>({ it.priority }, { it.order })
