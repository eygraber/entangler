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

package com.toasttab.entangler.analyzer.shared

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private class Counted(
    key: String
) : Place(key) {
    val holders = AtomicInteger()
    val disposals = AtomicInteger()
}

class PlacesTest {
    private var time = Instant.EPOCH
    private val disposed = CopyOnWriteArrayList<String>()
    private val places = Places<Place>(InstantSource { time }) { disposed += it.key }

    private fun use(key: String, limit: Int): Place {
        time += Duration.ofNanos(1)
        return places.enter(key) { Place(key) }.also { places.leave(it, limit) }
    }

    @Test
    fun `a key keeps its place while the places are within the limit`() {
        val first = use("a", 2)
        use("b", 2)

        assertThat(use("a", 2)).isSameInstanceAs(first)
        assertThat(disposed).isEmpty()
    }

    @Test
    fun `the least recently used unused place beyond the limit is disposed`() {
        use("a", 2)
        use("b", 2)
        use("a", 2)
        use("c", 2)

        assertThat(disposed).containsExactly("b")
    }

    @Test
    fun `a place in use is not disposed`() {
        val held = places.enter("a") { Place("a") }
        use("b", 0)

        assertThat(disposed).containsExactly("b")
        places.leave(held, 0)
        assertThat(disposed).containsExactly("b", "a").inOrder()
    }

    @Test
    fun `a dropped place is disposed when its last user leaves, and its key gets a new place`() {
        val first = places.enter("a") { Place("a") }
        val second = places.enter("a") { Place("a") }
        places.drop(first)

        val next = places.enter("a") { Place("a") }
        places.leave(first, 2)
        assertThat(disposed).isEmpty()
        places.leave(second, 2)

        assertThat(second).isSameInstanceAs(first)
        assertThat(next).isNotSameInstanceAs(first)
        assertThat(disposed).containsExactly("a")
    }

    @Test
    fun `releasing disposes the named places that nobody is using, and leaves the others`() {
        use("a", 9)
        use("b", 9)
        val held = places.enter("c") { Place("c") }

        val released = places.release(listOf("a", "c", "absent"))

        assertThat(released).isEqualTo(1)
        assertThat(disposed).containsExactly("a")
        assertThat(places.all().map { it.key }).containsExactly("b", "c")
        places.leave(held, 9)
    }

    @Test
    fun `trim disposes the places unused for longer than the idle time`() {
        use("a", 9)
        use("b", 9)
        time = Instant.EPOCH + Duration.ofMillis(3)
        use("c", 9)
        time = Instant.EPOCH + Duration.ofMillis(5)

        val closed = places.trim(Duration.ofMillis(3))

        assertThat(closed).isEqualTo(2)
        assertThat(disposed).containsExactly("a", "b").inOrder()
    }

    @Test
    fun `close disposes every place`() {
        use("a", 9)
        use("b", 9)

        places.close()

        assertThat(disposed.toSet()).containsExactly("a", "b")
        assertThat(places.all()).isEmpty()
    }

    @Test
    fun `under contention no place is disposed while in use, and every removed place is disposed once`() {
        val made = ConcurrentLinkedQueue<Counted>()
        val faults = AtomicInteger()
        val counted =
            Places<Counted>(InstantSource.system()) { place ->
                if (place.holders.get() != 0 || place.disposals.incrementAndGet() != 1) {
                    faults.incrementAndGet()
                }
            }
        val threads = Executors.newFixedThreadPool(8)

        threads
            .invokeAll(
                List(8) { thread ->
                    Callable {
                        repeat(5_000) { round ->
                            val key = "key-${(thread + round) % 6}"
                            val place = counted.enter(key) { Counted(key).also { made += it } }
                            place.holders.incrementAndGet()
                            if (place.disposals.get() != 0) {
                                faults.incrementAndGet()
                            }
                            place.holders.decrementAndGet()
                            counted.leave(place, 3)
                        }
                    }
                }
            )
            .forEach { it.get() }
        threads.shutdown()

        assertThat(faults.get()).isEqualTo(0)
        assertThat(counted.all().size).isAtMost(3)
        assertThat(made.count { it.disposals.get() == 1 }).isEqualTo(made.size - counted.all().size)
    }
}
