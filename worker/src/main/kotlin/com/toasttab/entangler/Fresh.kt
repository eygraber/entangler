package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Duration

/** How long a fact about a file another program can change is believed before it is read again. */
internal const val FRESH_MILLIS = 1_000L

/**
 * Remembers each answer for a short time, so a fact that another program can change is read at most once per interval. Requests
 * for a key that is being read wait for that read.
 */
internal class Fresh<K : Any, V>(
    millis: Long
) {
    private class Answer<V>(
        val value: V
    )

    private val answers = Caffeine.newBuilder().expireAfterWrite(Duration.ofMillis(millis)).executor(Runnable::run).build<K, Answer<V>>()

    fun get(key: K, read: (K) -> V): V =
        answers.get(key) { Answer(read(it)) }.value

    fun clear() {
        answers.invalidateAll()
    }
}
