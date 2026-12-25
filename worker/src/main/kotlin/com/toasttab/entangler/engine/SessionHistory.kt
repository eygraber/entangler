package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Duration
import java.time.Instant
import java.time.InstantSource

/**
 * Says why a kept compiler session had to be built, from the sessions this worker has used before.
 *
 * @param idle how long a session goes unused before it is closed
 */
internal class SessionHistory(
    private val idle: Duration,
    private val clock: InstantSource
) {
    private val used = Caffeine.newBuilder().maximumSize(REMEMBERED).build<String, Instant>().asMap()
    private val serving = Caffeine.newBuilder().maximumSize(REMEMBERED).build<String, String>().asMap()

    /**
     * Notes a run in the session named [session], kept for [purpose]. When the run [built] the session, returns why it was not
     * there: `first use`, `inputs changed` (another session served the purpose before), `closed idle`, or `evicted` (closed to
     * make room, or after a run in it failed).
     */
    fun note(session: String, purpose: String, built: Boolean): String? {
        val time = clock.instant()
        val last = used.put(session, time)
        val before = serving.put(purpose, session)
        if (!built) {
            return null
        }
        return when {
            last != null && Duration.between(last, time) >= idle -> "closed idle"
            last != null -> "evicted"
            before != null && before != session -> "inputs changed"
            else -> "first use"
        }
    }
}

/** How many sessions and purposes are remembered. A rebuild names a new session, so a long-lived worker sees many. */
private const val REMEMBERED = 10_000L
