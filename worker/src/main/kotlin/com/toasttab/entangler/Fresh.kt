package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.CacheLoader
import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Duration
import java.util.concurrent.Executor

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

/**
 * Answers with what it last read for a key, and once that is older than the interval reads again on [refresher] after answering.
 * A request therefore never waits for a fact that is slow to read after a pause, and the first one after a change may get the
 * answer from before it. The first request for a key does the reading itself.
 *
 * @param read the value for a key, given the value last read for it, or null the first time
 */
internal class Refreshed<K : Any, V : Any>(
    millis: Long,
    refresher: Executor,
    read: (K, V?) -> V
) {
    private val answers =
        Caffeine.newBuilder().refreshAfterWrite(Duration.ofNanos((millis * 1_000_000).coerceAtLeast(1))).executor(refresher).build(
            object : CacheLoader<K, V> {
                override fun load(key: K): V =
                    read(key, null)

                override fun reload(key: K, oldValue: V): V =
                    read(key, oldValue)
            }
        )

    fun get(key: K): V =
        answers.get(key)

    fun clear() {
        answers.invalidateAll()
    }
}
