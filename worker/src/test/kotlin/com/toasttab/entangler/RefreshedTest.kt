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
import java.time.Duration
import java.util.concurrent.Executor

private val INTERVAL = Duration.ofMillis(20)

class RefreshedTest {
    private val later = mutableListOf<Runnable>()
    private val reads = mutableListOf<Pair<String, Int?>>()
    private var now = Duration.ZERO

    private fun counting(refresher: Executor): Refreshed<String, Int> =
        Refreshed(INTERVAL, UNUSED, refresher, { now }) { key, last ->
            reads += key to last
            (last ?: 0) + 1
        }

    @Test
    fun `the first request for a key does the reading, and requests within the interval read nothing`() {
        val refreshed = counting(later::add)

        assertThat(refreshed.get("a")).isEqualTo(1)
        assertThat(refreshed.get("a")).isEqualTo(1)
        assertThat(refreshed.get("b")).isEqualTo(1)

        assertThat(reads).containsExactly("a" to null, "b" to null).inOrder()
    }

    @Test
    fun `a request after the interval is answered with what was read before, and what is read then answers the next`() {
        val refreshed = counting(later::add)
        refreshed.get("a")
        now += INTERVAL.multipliedBy(2)

        val stale = refreshed.get("a")
        val again = refreshed.get("a")
        later.toList().forEach(Runnable::run)

        assertThat(stale).isEqualTo(1)
        assertThat(again).isEqualTo(1)
        assertThat(refreshed.get("a")).isEqualTo(2)
        assertThat(reads).containsExactly("a" to null, "a" to 1).inOrder()
    }

    @Test
    fun `with nothing to hand the reading to, a request after the interval is answered with what it reads`() {
        val refreshed = counting(Runnable::run)
        refreshed.get("a")
        now += INTERVAL.multipliedBy(2)

        assertThat(refreshed.get("a")).isEqualTo(2)
    }

    @Test
    fun `an answer nothing asks for is forgotten, and the next request reads from nothing`() {
        val refreshed =
            Refreshed<String, Int>(Duration.ofMinutes(1), INTERVAL, Runnable::run, { now }) { key, last ->
                reads += key to last
                (last ?: 0) + 1
            }
        refreshed.get("a")
        now += INTERVAL.multipliedBy(3)

        assertThat(refreshed.get("a")).isEqualTo(1)
        assertThat(reads).containsExactly("a" to null, "a" to null).inOrder()
    }

    @Test
    fun `a reading that fails leaves the last answer in place`() {
        var failing = false
        val refreshed =
            Refreshed<String, Int>(INTERVAL, UNUSED, Runnable::run, { now }) { _, last ->
                check(!failing) { "cannot be read" }
                (last ?: 0) + 1
            }
        refreshed.get("a")
        now += INTERVAL.multipliedBy(2)
        failing = true

        assertThat(refreshed.get("a")).isEqualTo(1)
        failing = false
        now += INTERVAL.multipliedBy(2)
        assertThat(refreshed.get("a")).isEqualTo(2)
    }

    @Test
    fun `once cleared, the next request does the reading again from nothing`() {
        val refreshed = counting(later::add)
        refreshed.get("a")

        refreshed.clear()

        assertThat(refreshed.get("a")).isEqualTo(1)
        assertThat(reads).containsExactly("a" to null, "a" to null)
    }
}
