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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

private val LIMIT = Duration.ofMinutes(20)
private val STEP = Duration.ofSeconds(30)
private val SECOND = Duration.ofSeconds(1)

class DeadlinesTest {
    private val deadlines = FakeDeadlines()
    private val ran = AtomicInteger()
    private var holding = false
    private val quiet =
        Quiet(deadlines, LIMIT, deadlines::now) {
            if (!holding) {
                ran.incrementAndGet()
            }
        }
    private val trailing = Trailing(deadlines, LIMIT, STEP, deadlines::now) { ran.incrementAndGet() }

    @Test
    fun `a quiet that lasts the limit runs the task once`() {
        quiet.touch()

        deadlines.pass(LIMIT - SECOND)
        val early = ran.get()
        deadlines.pass(SECOND)
        deadlines.pass(LIMIT.multipliedBy(3))

        assertThat(early).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    fun `each touch starts the quiet over, with one deadline waiting however many touches there are`() {
        quiet.touch()
        repeat(5) {
            deadlines.pass(LIMIT - SECOND)
            quiet.touch()
        }
        val waiting = deadlines.size
        deadlines.pass(LIMIT - SECOND)
        val early = ran.get()
        deadlines.pass(SECOND)

        assertThat(waiting).isEqualTo(1)
        assertThat(early).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
    }

    @Test
    fun `a cancelled quiet runs nothing until it is touched again`() {
        quiet.touch()
        quiet.cancel()
        deadlines.pass(LIMIT)
        val cancelled = ran.get()

        quiet.touch()
        deadlines.pass(LIMIT)

        assertThat(cancelled).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
    }

    @Test
    fun `a task that gave up when its time came runs as soon as it is asked to wait again, the quiet having lasted`() {
        holding = true
        quiet.touch()
        deadlines.pass(LIMIT.multipliedBy(2))
        val held = deadlines.size

        holding = false
        quiet.resume()
        deadlines.pass(Duration.ZERO)

        assertThat(held).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
    }

    @Test
    fun `a task that gave up waits for the rest of the quiet when something touched it since`() {
        holding = true
        quiet.touch()
        deadlines.pass(LIMIT)
        holding = false
        quiet.touch()
        deadlines.pass(SECOND)

        quiet.resume()
        deadlines.pass(LIMIT - SECOND.multipliedBy(2))
        val early = ran.get()
        deadlines.pass(SECOND)

        assertThat(early).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
    }

    @Test
    fun `what is noted runs the task once the delay has passed, and within a step after it`() {
        deadlines.pass(Duration.ofSeconds(7))
        trailing.note()

        deadlines.pass(LIMIT - SECOND)
        val early = ran.get()
        deadlines.pass(STEP + SECOND)

        assertThat(early).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    fun `notes within one step share a run, and no more deadlines wait than the delay has steps`() {
        repeat(10) {
            trailing.note()
        }
        val shared = deadlines.size
        repeat(200) {
            deadlines.pass(Duration.ofSeconds(11))
            trailing.note()
        }

        assertThat(shared).isEqualTo(1)
        assertThat(deadlines.size).isAtMost((LIMIT.dividedBy(STEP) + 1).toInt())
        deadlines.pass(LIMIT + STEP)
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    @Timeout(60)
    fun `the worker's timers run a task after its delay and not one that was cancelled`() {
        val failures = mutableListOf<String>()
        val timers = Timers { what, _ -> failures += what }
        val done = CountDownLatch(1)
        val cancelled = timers.after(Duration.ofHours(1)) { ran.incrementAndGet() }
        cancelled.cancel()
        val waiting = timers.size

        timers.after(Duration.ofMillis(20)) { done.countDown() }
        done.await()

        assertThat(waiting).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(0)
        assertThat(failures).isEmpty()
    }

    @Test
    @Timeout(60)
    fun `the worker's timers run a task once its delay has passed, and report one that throws`() {
        val reported = CopyOnWriteArrayList<String>()
        val failed = CountDownLatch(1)
        val done = CountDownLatch(1)
        val timers =
            Timers { where, failure ->
                reported += "$where: ${failure.message}"
                failed.countDown()
            }

        timers.after(Duration.ZERO) { error("task broke") }
        timers.after(Duration.ZERO, done::countDown)
        failed.await()
        done.await()

        assertThat(reported).containsExactly("deadline: task broke")
    }

    @Test
    fun `a deadline of the worker's timers that is cancelled waits no longer`() {
        val timers = Timers { _, failure -> throw failure }
        val waiting = timers.after(Duration.ofHours(1)) { ran.incrementAndGet() }
        val before = timers.size

        waiting.cancel()

        assertThat(before).isEqualTo(1)
        assertThat(timers.size).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(0)
    }
}
