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
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/** How long a fact about a file another program can change is believed before it is read again. */
internal val FRESH: Duration = Duration.ofSeconds(1)

/** How long what was read is kept once nothing asks for it. */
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

    /** Has the next request for [key] read again, for a reader that was told the answer changed. */
    fun forget(key: K) {
        answers.invalidate(key)
    }

    /** Has the next request for every key read again. */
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
 * @param dropped told the key of an answer that was dropped unused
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

    fun get(key: K): V {
        val known = answers.get(key) { again(it, null) }
        if (!known.stale) {
            return known.value
        }
        return checkNotNull(answers.asMap().compute(key) { _, last -> if (last != null && !last.stale) last else again(key, last) }).value
    }

    /** Has the next request for [key] read again. */
    fun changed(key: K) {
        answers.policy().getIfPresentQuietly(key)?.changes?.incrementAndGet()
    }

    /** Has the next request for every key read again. */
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

    /** Reads the value for [key] now, as for a key that was never asked for, and answers with that. */
    fun again(key: K): V {
        answers.invalidate(key)
        return answers.get(key)
    }

    fun clear() {
        answers.invalidateAll()
    }
}
