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

import com.github.benmanes.caffeine.cache.Scheduler
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class KeptTest {
    private var now = Duration.ZERO
    private val reads = CopyOnWriteArrayList<Pair<String, Int?>>()
    private val dropped = mutableListOf<String>()

    @Volatile
    private var during: () -> Unit = {}
    private val kept =
        Kept<String, Int>(
            Duration.ofMinutes(30),
            { now },
            Scheduler.disabledScheduler(),
            { key, last ->
                reads += key to last
                during()
                reads.size
            },
            { dropped += it },
        )

    @Test
    fun `an answer is read once and then kept, however long ago it was read`() {
        val first = kept.get("a")
        now += Duration.ofMinutes(20)

        assertThat(kept.get("a")).isEqualTo(first)
        assertThat(reads).containsExactly("a" to null)
    }

    @Test
    fun `a key told to have changed is read again at the next request, given what was read before`() {
        kept.get("a")
        kept.get("b")

        kept.changed("a")

        assertThat(kept.get("a")).isEqualTo(3)
        assertThat(kept.get("b")).isEqualTo(2)
        assertThat(reads).containsExactly("a" to null, "b" to null, "a" to 1).inOrder()
    }

    @Test
    fun `a change told while a key is read has the next request read it once more`() {
        kept.get("a")
        kept.changed("a")
        during = { kept.changed("a") }
        kept.get("a")
        during = {}

        assertThat(kept.get("a")).isEqualTo(3)
        assertThat(kept.get("a")).isEqualTo(3)
    }

    @Test
    fun `a request does not wait for the read of another key, even one with the same hash`() {
        val begun = CountDownLatch(1)
        val release = CountDownLatch(1)
        during = {
            begun.countDown()
            release.await()
        }
        val slow = CompletableFuture.supplyAsync { kept.get("Aa") }
        begun.await()
        during = {}

        val other = CompletableFuture.supplyAsync { kept.get("BB") }.get(30, TimeUnit.SECONDS)
        release.countDown()

        assertThat("Aa".hashCode()).isEqualTo("BB".hashCode())
        assertThat(other).isEqualTo(2)
        assertThat(slow.get(30, TimeUnit.SECONDS)).isEqualTo(2)
        assertThat(reads).containsExactly("Aa" to null, "BB" to null).inOrder()
    }

    @Test
    fun `requests for a key that is being read wait for that read and get its answer`() {
        val begun = CountDownLatch(1)
        val release = CountDownLatch(1)
        during = {
            begun.countDown()
            release.await()
        }
        val first = CompletableFuture.supplyAsync { kept.get("a") }
        begun.await()
        val second = CompletableFuture.supplyAsync { kept.get("a") }

        release.countDown()

        assertThat(listOf(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS))).containsExactly(1, 1)
        assertThat(reads).containsExactly("a" to null)
    }

    @Test
    fun `a read that fails fails the requests that waited for it, and the next request reads again`() {
        during = { error("unreadable") }

        val failure = assertThrows<IllegalStateException> { kept.get("a") }
        during = {}

        assertThat(failure).hasMessageThat().isEqualTo("unreadable")
        assertThat(kept.get("a")).isEqualTo(2)
    }

    @Test
    fun `every key is read again when all are told to have changed`() {
        kept.get("a")
        kept.get("b")

        kept.changed()

        assertThat(listOf(kept.get("a"), kept.get("b"))).containsExactly(3, 4).inOrder()
    }

    @Test
    fun `an answer nothing asked for in a long time is dropped, and its key is told`() {
        kept.get("a")
        kept.get("b")
        now += Duration.ofMinutes(20)
        kept.get("b")
        now += Duration.ofMinutes(20)

        kept.get("b")
        kept.get("a")

        assertThat(dropped).containsExactly("a")
        assertThat(reads).containsExactly("a" to null, "b" to null, "a" to null).inOrder()
    }
}
