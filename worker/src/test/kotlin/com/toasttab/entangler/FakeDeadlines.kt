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

/** Deadlines that come when a test lets time [pass], each run on the thread that does. */
internal class FakeDeadlines : Deadlines {
    private class Waiting(
        val at: Duration,
        val task: () -> Unit
    )

    private val waiting = mutableListOf<Waiting>()

    /** The time, which only [pass] moves. */
    @Volatile
    var now: Duration = Duration.ZERO
        private set

    /** How many deadlines wait. */
    val size: Int
        get() = synchronized(waiting) { waiting.size }

    override fun after(delay: Duration, task: () -> Unit): Deadline {
        val added = Waiting(now + delay, task)
        synchronized(waiting) { waiting += added }
        return Deadline { synchronized(waiting) { waiting -= added } }
    }

    /** Moves the time on by [time] and runs each deadline that comes, in order of time. */
    fun pass(time: Duration) {
        val until = now + time
        while (true) {
            val next = synchronized(waiting) { waiting.filter { it.at <= until }.minByOrNull { it.at }?.also { waiting -= it } } ?: break
            now = next.at
            next.task()
        }
        now = until
    }
}

/** Deadlines that never come, for a test of something else. */
internal object Never : Deadlines {
    override fun after(delay: Duration, task: () -> Unit): Deadline =
        Deadline {}
}
