package com.toasttab.entangler.engine

import java.util.PriorityQueue
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Someone is waiting on the answer. */
internal const val URGENT = 0

/** Work started ahead of need, such as analyzing a file when the agent reads it. */
internal const val SPECULATIVE = 2

/**
 * A [ThreadPoolExecutor] over a priority queue, so the most urgent waiting job runs first, with lanes on top.
 *
 * A lane names something only one job may use at a time, such as a kept compiler session. Jobs in one lane never overlap. Jobs in
 * different lanes, and jobs without a lane, run side by side. The executor holds one job of a lane at a time, and the lane's other
 * jobs wait outside it, so they never hold a thread.
 */
internal class Pool(name: String, private val threads: Int, private val onError: (String, Throwable) -> Unit) {
    /** A submitted job. Its priority only ever becomes more urgent, and only while no queue holds the job. */
    inner class Job(var priority: Int, private val order: Long, val lane: String?, private val body: () -> Unit) : Runnable, Comparable<Job> {
        override fun run() {
            try {
                body()
            } catch (failure: Throwable) {
                onError("pool job", failure)
            } finally {
                lane?.let(::finished)
            }
        }

        override fun compareTo(other: Job): Int =
            compareValuesBy(this, other, { it.priority }, { it.order })
    }

    /** A lane with a job in the executor, and the jobs waiting for that one to end. */
    private class Lane(var inExecutor: Job) {
        val behind = PriorityQueue<Job>()
    }

    private val executor =
        ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, PriorityBlockingQueue(), Thread.ofPlatform().name("$name-", 1).daemon(true).factory())
    private val lanes = HashMap<String, Lane>()
    private var submitted = 0L

    init {
        executor.prestartAllCoreThreads()
    }

    fun submit(priority: Int, lane: String?, body: () -> Unit): Job =
        synchronized(lanes) {
            val job = Job(priority, submitted++, lane, body)
            val busy = lane?.let(lanes::get)
            if (busy != null) {
                busy.behind += job
                overtake(busy)
            } else {
                lane?.let { lanes[it] = Lane(job) }
                executor.execute(job)
            }
            job
        }

    /** Makes [job] at least as urgent as [priority] if it has not started. */
    fun promote(job: Job, priority: Int) {
        synchronized(lanes) {
            if (priority >= job.priority) {
                return
            }
            val lane = job.lane?.let(lanes::get)
            if (lane != null && lane.behind.remove(job)) {
                job.priority = priority
                lane.behind += job
                overtake(lane)
            } else if (executor.remove(job)) {
                job.priority = priority
                executor.execute(job)
            }
        }
    }

    /** How many jobs have not started. */
    fun backlog(): Int =
        synchronized(lanes) { executor.queue.size + lanes.values.sumOf { it.behind.size } }

    /** How many threads have nothing to run. */
    fun idle(): Int =
        threads - executor.activeCount

    /** Swaps the lane's job in the executor for a more urgent one waiting behind it, if the one in the executor has not started. */
    private fun overtake(lane: Lane) {
        val first = lane.behind.peek() ?: return
        val waiting = lane.inExecutor
        if (first < waiting && executor.remove(waiting)) {
            lane.behind.remove(first)
            lane.behind += waiting
            lane.inExecutor = first
            executor.execute(first)
        }
    }

    /** Hands the lane's most urgent waiting job to the executor, or forgets the lane when none waits. */
    private fun finished(name: String) {
        synchronized(lanes) {
            val lane = lanes.getValue(name)
            val next = lane.behind.poll()
            if (next == null) {
                lanes.remove(name)
            } else {
                lane.inExecutor = next
                executor.execute(next)
            }
        }
    }
}
