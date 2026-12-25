package com.toasttab.entangler.engine

import java.util.PriorityQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Someone is waiting on the answer. */
internal const val URGENT = 0

/** Work started ahead of need, such as analyzing a file when the agent reads it. */
internal const val SPECULATIVE = 2

/**
 * Runs jobs on [executor], at most [threads] at once, never two of one lane at once, most urgent first.
 *
 * A lane names something only one job may use at a time, such as a kept compiler session. A job without a lane has a lane to
 * itself. Every waiting job is held here, so [executor] only receives a job when a thread is free for it.
 */
internal class Pool(
    private val threads: Int,
    private val executor: ExecutorService,
    private val onError: (String, Throwable) -> Unit
) {
    /** A submitted job. Its priority only ever becomes more urgent. */
    class Job(
        var priority: Int,
        val order: Long,
        val lane: String?,
        val body: () -> Unit
    )

    constructor(name: String, threads: Int, onError: (String, Throwable) -> Unit) :
        this(threads, Executors.newFixedThreadPool(threads, Thread.ofPlatform().name("$name-", 1).daemon(true).factory()), onError)

    private val lock = ReentrantLock()
    private val running = mutableMapOf<Any, PriorityQueue<Job>>()
    private val startable = mutableMapOf<Any, PriorityQueue<Job>>()
    private var waiting = 0
    private var submitted = 0L

    fun submit(priority: Int, lane: String?, body: () -> Unit): Job =
        lock.withLock {
            val job = Job(priority, submitted++, lane, body)
            val behind = running[job.slot()]
            (behind ?: startable.getOrPut(job.slot()) { PriorityQueue(1, URGENCY) }) += job
            waiting++
            if (behind == null) {
                startNext()
            }
            job
        }

    /** Makes [job] at least as urgent as [priority] if it has not started. */
    fun promote(job: Job, priority: Int) {
        lock.withLock {
            val queue = running[job.slot()] ?: startable[job.slot()]
            if (priority < job.priority && queue != null && queue.remove(job)) {
                job.priority = priority
                queue += job
            }
        }
    }

    /** How many jobs have not started. */
    fun backlog(): Int =
        lock.withLock { waiting }

    /** How many threads have nothing to run. */
    fun idle(): Int =
        lock.withLock { threads - running.size }

    /** Starts the most urgent job whose lane is free, if a thread is free. Its lane's other jobs wait until it ends. */
    private fun startNext() {
        if (running.size >= threads) {
            return
        }
        val (slot, queue) = startable.entries.minWithOrNull(compareBy(URGENCY) { it.value.peek() }) ?: return
        startable.remove(slot)
        running[slot] = queue
        val job = queue.remove()
        waiting--
        executor.execute {
            try {
                job.body()
            } catch (failure: Throwable) {
                onError("pool job", failure)
            } finally {
                ended(slot)
            }
        }
    }

    private fun ended(slot: Any) {
        lock.withLock {
            running.remove(slot)?.takeIf { it.isNotEmpty() }?.let { startable[slot] = it }
            startNext()
        }
    }

    private fun Job.slot(): Any =
        lane ?: this
}

private val URGENCY = compareBy<Pool.Job>({ it.priority }, { it.order })
