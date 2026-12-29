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

import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Where something long-lived is kept between requests. [key] names what it is built from. */
open class Place(
    val key: String
) {
    internal val users = AtomicInteger()

    @Volatile
    internal var usedAt: Instant = Instant.EPOCH

    @Volatile
    internal var dropped = false
}

/**
 * Places by key. Beyond a limit, the least recently used places that nobody is using are disposed.
 *
 * A place gains users only inside the map's `compute` for its key, which is also where it is removed, so a place removed with no
 * users is never used again.
 *
 * @param clock the time a place is stamped with at each use
 * @param dispose releases what a place holds. It is called once, after the place is removed and its last user has left.
 */
class Places<P : Place>(
    private val clock: InstantSource,
    private val dispose: (P) -> Unit
) : AutoCloseable {
    private val places = ConcurrentHashMap<String, P>()

    /** The place for [key], made by [create] when there is none. The caller uses it until it calls [leave]. */
    fun enter(key: String, create: () -> P): P =
        checkNotNull(
            places.compute(key) { _, place ->
                (place ?: create()).also {
                    it.users.incrementAndGet()
                    it.usedAt = clock.instant()
                }
            }
        )

    /** Ends one use of [place], then disposes the least recently used unused places beyond [limit]. */
    fun leave(place: P, limit: Int) {
        place.usedAt = clock.instant()
        if (place.users.decrementAndGet() == 0 && place.dropped) {
            dispose(place)
        }
        val excess = places.size - limit
        if (excess > 0) {
            unused().take(excess).forEach { evict(it.place) }
        }
    }

    /** Takes [place] out, so the next [enter] for its key makes a new one. It is disposed when its last user leaves. */
    fun drop(place: P) {
        place.dropped = true
        places.remove(place.key, place)
    }

    /** Disposes the unused places last used more than [idle] ago, and returns how many. */
    fun trim(idle: Duration): Int {
        val time = clock.instant()
        return unused().filter { Duration.between(it.usedAt, time) > idle }.count { evict(it.place) }
    }

    /** Disposes the places for [keys] that nobody is using, and returns how many. */
    fun release(keys: Collection<String>): Int =
        keys.mapNotNull(places::get).count { it.users.get() == 0 && evict(it) }

    /** Every place there is, in use or not. */
    fun all(): Collection<P> =
        places.values

    override fun close() {
        places.values.toList().forEach { place ->
            if (places.remove(place.key, place)) {
                dispose(place)
            }
        }
    }

    /** Places with no users, least recently used first. Each time is read once, as it can change during the sort. */
    private fun unused(): List<Unused<P>> =
        places.values.filter { it.users.get() == 0 }.map { Unused(it, it.usedAt) }.sortedBy { it.usedAt }

    /** Removes [place] and disposes it, unless someone entered it after it was found unused. */
    private fun evict(place: P): Boolean {
        var evicted = false
        places.computeIfPresent(place.key) { _, current ->
            evicted = current === place && place.users.get() == 0
            current.takeUnless { evicted }
        }
        if (evicted) {
            dispose(place)
        }
        return evicted
    }

    private class Unused<P>(
        val place: P,
        val usedAt: Instant
    )
}
