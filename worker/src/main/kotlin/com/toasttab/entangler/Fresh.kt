package com.toasttab.entangler

import java.util.concurrent.ConcurrentHashMap

/** How long a fact about a file another program can change is believed before it is read again. */
internal const val FRESH_MILLIS = 1_000L

/** Remembers each answer for a short time, so a fact that another program can change is read at most once per interval. */
internal class Fresh<K : Any, V>(millis: Long) {
    private class Entry<V>(val at: Long, val value: V)

    private val nanos = millis * 1_000_000
    private val entries = ConcurrentHashMap<K, Entry<V>>()

    fun get(key: K, read: (K) -> V): V {
        val now = System.nanoTime()
        entries[key]?.takeIf { now - it.at < nanos }?.let { return it.value }
        val value = read(key)
        entries[key] = Entry(now, value)
        return value
    }

    fun clear() {
        entries.clear()
    }
}
