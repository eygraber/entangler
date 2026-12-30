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

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Schedules tasks to run once after a delay. */
internal fun interface Deadlines {
    /** Runs [task] once [delay] has passed, unless the deadline returned is cancelled first. */
    fun after(delay: Duration, task: () -> Unit): Deadline
}

/** A task that is waiting for its time. */
internal fun interface Deadline {
    /** Keeps the task from running, when it has not started. */
    fun cancel()
}

/**
 * Tracks the worker's deadlines on one thread that sleeps until the nearest deadline. Each task runs on its own virtual
 * thread, so a slow task does not delay others.
 *
 * @param onError called when a task throws
 */
internal class Timers(
    private val onError: (String, Throwable) -> Unit
) : Deadlines {
    private val timer =
        ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("deadlines").factory()).apply {
            removeOnCancelPolicy = true
        }

    /** How many deadlines are waiting. */
    val size: Int
        get() = timer.queue.size

    override fun after(delay: Duration, task: () -> Unit): Deadline {
        val waiting = timer.schedule({ Thread.ofVirtual().name("deadline").start { run(task) } }, delay.toNanos(), TimeUnit.NANOSECONDS)
        return Deadline { waiting.cancel(false) }
    }

    private fun run(task: () -> Unit) {
        try {
            task()
        } catch (failure: Throwable) {
            onError("deadline", failure)
        }
    }
}

/**
 * Runs [task] once nothing has [touch]ed this for [limit]. A touch moves the time without a call to [deadlines]: the deadline
 * that is waiting looks, when it comes, at how long ago the last touch was and waits for the rest.
 *
 * @param now the clock used to measure inactivity, with readings like [monotonic]'s
 */
internal class Quiet(
    private val deadlines: Deadlines,
    private val limit: Duration,
    private val now: () -> Duration,
    private val task: () -> Unit
) {
    private var last = now()
    private var waiting: Deadline? = null

    /** Restarts the inactivity period. */
    @Synchronized
    fun touch() {
        last = now()
        resume()
    }

    /** Has the task run when the quiet has lasted, or waits for the rest of it, for a task that gave up when its time came. */
    @Synchronized
    fun resume() {
        if (waiting == null) {
            waiting = deadlines.after(maxOf(last + limit - now(), Duration.ZERO), ::due)
        }
    }

    /** Cancels the pending deadline. A later touch schedules another. */
    @Synchronized
    fun cancel() {
        waiting?.cancel()
        waiting = null
    }

    private fun due() {
        synchronized(this) {
            waiting = null
            if (now() - last < limit) {
                resume()
                return
            }
        }
        task()
    }
}

/**
 * Runs [task] once [delay] after each [note], with notes that fall within one [step] of time sharing a run. No more than
 * `delay / step + 1` deadlines wait at a time, however many notes there are.
 *
 * @param now the clock the delay is measured by, a reading like [monotonic]'s
 */
internal class Trailing(
    private val deadlines: Deadlines,
    private val delay: Duration,
    private val step: Duration,
    private val now: () -> Duration,
    private val task: () -> Unit
) {
    private val waiting = ConcurrentHashMap.newKeySet<Long>()

    fun note() {
        val time = now()
        val slot = (time + delay).dividedBy(step) + 1
        if (waiting.add(slot)) {
            deadlines.after(step.multipliedBy(slot) - time) {
                waiting.remove(slot)
                task()
            }
        }
    }
}
