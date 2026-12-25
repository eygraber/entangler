package com.toasttab.entangler.bridge

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Where something long-lived is kept between requests. [key] names what it is built from. */
open class Place(
    val key: String
) {
    internal val users = AtomicInteger()

    @Volatile
    internal var usedAt = 0L

    @Volatile
    internal var dropped = false
}

/**
 * Places by key. Beyond a limit, the least recently used places that nobody is using are disposed.
 *
 * A place gains users only inside the map's `compute` for its key, which is also where it is removed, so a place removed with no
 * users is never used again.
 *
 * @param now a clock in nanoseconds
 * @param dispose releases what a place holds. It is called once, after the place is removed and its last user has left.
 */
class Places<P : Place>(
    private val now: () -> Long,
    private val dispose: (P) -> Unit
) : AutoCloseable {
    private val places = ConcurrentHashMap<String, P>()

    /** The place for [key], made by [create] when there is none. The caller uses it until it calls [leave]. */
    fun enter(key: String, create: () -> P): P =
        places.compute(key) { _, place ->
            (place ?: create()).also {
                it.users.incrementAndGet()
                it.usedAt = now()
            }
        }!!

    /** Ends one use of [place], then disposes the least recently used unused places beyond [limit]. */
    fun leave(place: P, limit: Int) {
        place.usedAt = now()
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

    /** Disposes the unused places last used more than [idleMillis] ago, then the least recently used ones beyond [keep]. */
    fun trim(idleMillis: Long, keep: Int): Int {
        val time = now()
        val unused = unused()
        val expired = unused.filter { time - it.usedAt > idleMillis * 1_000_000 }
        val excess = places.size - expired.size - keep
        return (expired + (unused - expired.toSet()).take(excess.coerceAtLeast(0))).count { evict(it.place) }
    }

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
        val usedAt: Long
    )
}
