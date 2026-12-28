package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.analyzer.api.Outcome
import java.util.concurrent.CompletableFuture

/**
 * Results by content hash while the worker runs: being computed, or finished and in memory. Requests for a key that is being
 * computed share the computation.
 */
internal class ResultCache(
    memoryLimit: Int
) {
    private val memory = Caffeine.newBuilder().maximumSize(
        memoryLimit.toLong()
    ).executor(Runnable::run).recordStats().buildAsync<String, Analysis>()

    /** The result for [key] that is being computed or is in memory. */
    fun known(key: String): CompletableFuture<Analysis>? =
        memory.getIfPresent(key)

    /** Shares the computation [start] begins with every request for [key] until [finish] names its result. */
    fun begin(key: String, start: () -> CompletableFuture<Analysis>): CompletableFuture<Analysis> =
        memory.get(key) { _, _ -> start() }

    /** Ends the computation for [key]. Its result is kept unless it failed. */
    fun finish(key: String, analysis: Analysis) {
        if (analysis.verdict.outcome == Outcome.FAILED) {
            memory.synchronous().invalidate(key)
        } else {
            memory.put(key, CompletableFuture.completedFuture(analysis.asCached()))
        }
    }

    /** What the memory holds, for the status report. */
    fun inMemory(): String {
        val results = memory.synchronous()
        results.cleanUp()
        return "${results.estimatedSize()} results in memory (${results.stats().evictionCount()} evicted)"
    }
}
