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

import com.github.benmanes.caffeine.cache.CacheLoader
import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.RemovalCause
import com.github.benmanes.caffeine.cache.Scheduler
import com.toasttab.entangler.analyzer.api.Memo
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/** How long file data that another program can change is cached before rereading. */
internal val FRESH: Duration = Duration.ofSeconds(1)

/** How long cached data is kept without a request. */
internal val UNUSED: Duration = Duration.ofMinutes(30)

/**
 * Remembers each answer for a short time, so a fact that another program can change is read at most once per interval. Requests
 * for a key that is being read wait for that read.
 */
internal class Fresh<K : Any, V>(
    interval: Duration
) : Memo<K, V> {
    private class Answer<V>(
        val value: V
    )

    private val answers = Caffeine.newBuilder().expireAfterWrite(interval).executor(Runnable::run).build<K, Answer<V>>()

    override fun get(key: K, read: (K) -> V): V =
        answers.get(key) { Answer(read(it)) }.value

    /** Forces the next request for [key] to reread after a change notification. */
    fun forget(key: K) {
        answers.invalidate(key)
    }

    /** Forces the next request for each key to reread. */
    fun clear() {
        answers.invalidateAll()
    }
}

/**
 * Answers with what it read for a key until it is told the key [changed], and reads again at the first request after that. A
 * change told while a read is under way has the request after it read once more.
 *
 * @param unused how long an answer is kept once nothing asks for its key
 * @param now the clock that is measured by, a reading like [monotonic]'s
 * @param expiry drops an unused answer when its time comes, where the default waits for the next request to notice
 * @param read the value for a key, given the value last read for it, or null the first time
 * @param dropped called with the key of an unused answer that was dropped
 */
internal class Kept<K : Any, V : Any>(
    unused: Duration,
    now: () -> Duration,
    expiry: Scheduler,
    private val read: (K, V?) -> V,
    dropped: (K) -> Unit
) {
    private class Answer<V>(
        val value: V,
        val changes: AtomicInteger,
        val read: Int
    ) {
        val stale: Boolean
            get() = changes.get() != read
    }

    private val answers =
        Caffeine
            .newBuilder()
            .expireAfterAccess(unused)
            .ticker { now().toNanos() }
            .scheduler(expiry)
            .executor(Runnable::run)
            .removalListener<K, Answer<V>> { key, _, cause ->
                if (key != null && cause != RemovalCause.REPLACED) {
                    dropped(key)
                }
            }
            .build<K, Answer<V>>()

    private val reading = ConcurrentHashMap<K, CompletableFuture<Answer<V>>>()

    /** The answer for [key]. A request waits for a read of its own key that is under way, and for no other key's. */
    fun get(key: K): V {
        answers.getIfPresent(key)?.takeIf { !it.stale }?.let { return it.value }
        val mine = CompletableFuture<Answer<V>>()
        val under = reading.putIfAbsent(key, mine)
        if (under != null) {
            return awaited(under).value
        }
        try {
            val last = answers.getIfPresent(key)
            val answer = if (last != null && !last.stale) last else again(key, last).also { answers.put(key, it) }
            mine.complete(answer)
            return answer.value
        } catch (failure: Throwable) {
            mine.completeExceptionally(failure)
            throw failure
        } finally {
            reading.remove(key, mine)
        }
    }

    private fun awaited(read: CompletableFuture<Answer<V>>): Answer<V> =
        try {
            read.join()
        } catch (failure: CompletionException) {
            throw failure.cause ?: failure
        }

    /** Forces the next request for [key] to reread. */
    fun changed(key: K) {
        answers.policy().getIfPresentQuietly(key)?.changes?.incrementAndGet()
    }

    /** Forces the next request for each key to reread. */
    fun changed() {
        answers.asMap().values.forEach { it.changes.incrementAndGet() }
    }

    private fun again(key: K, last: Answer<V>?): Answer<V> {
        val changes = last?.changes ?: AtomicInteger()
        val before = changes.get()
        return Answer(read(key, last?.value), changes, before)
    }
}

/**
 * Answers with what it last read for a key, and once that is older than the interval reads again on [refresher] after answering.
 * A request therefore never waits for a fact that is slow to read after a pause, and the first one after a change may get the
 * answer from before it. The first request for a key does the reading itself.
 *
 * @param unused how long an answer is kept once nothing asks for its key
 * @param now the clock both are measured by, a reading like [monotonic]'s
 * @param read the value for a key, given the value last read for it, or null the first time
 */
internal class Refreshed<K : Any, V : Any>(
    interval: Duration,
    unused: Duration,
    refresher: Executor,
    now: () -> Duration,
    read: (K, V?) -> V
) {
    private val answers =
        Caffeine
            .newBuilder()
            .refreshAfterWrite(interval.coerceAtLeast(Duration.ofNanos(1)))
            .expireAfterAccess(unused)
            .executor(refresher)
            .ticker { now().toNanos() }
            .build(
                object : CacheLoader<K, V> {
                    override fun load(key: K): V =
                        read(key, null)

                    override fun reload(key: K, oldValue: V): V =
                        read(key, oldValue)
                }
            )

    fun get(key: K): V =
        answers.get(key)

    /** Reads and returns the value for [key] now, as on its first request. */
    fun again(key: K): V {
        answers.invalidate(key)
        return answers.get(key)
    }

    fun clear() {
        answers.invalidateAll()
    }
}
