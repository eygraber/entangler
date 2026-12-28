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

package com.toasttab.entangler.engine

/**
 * Which agent sessions use which of the compiler sessions the analyzers keep alive. A compiler session belongs to a classpath,
 * so agent sessions in one checkout share it, and it can be closed once none of them holds it.
 *
 * So many agent sessions hold compiler sessions at once. One more takes the place of the one that has gone longest without
 * asking for an analysis.
 *
 * @param limit how many agent sessions hold compiler sessions at once
 */
internal class Holders(
    private val limit: Int
) {
    /** A compiler session, by the analyzer that keeps it and the name the analyzer keeps it under. */
    data class Held(
        val analyzer: String,
        val environment: String
    )

    private val held = LinkedHashMap<String, MutableSet<Held>>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    /** How many agent sessions hold a compiler session. */
    val size: Int
        @Synchronized get() = held.size

    /** How many agent sessions gave up their compiler sessions to stay within the limit. */
    @Volatile
    var displaced = 0
        private set

    /**
     * Notes that the agent session [holder] uses the compiler sessions [environments] of [analyzer]. Returns the compiler
     * sessions nothing holds any more, because the agent sessions beyond the limit that held them gave them up.
     */
    @Synchronized
    fun hold(holder: String, analyzer: String, environments: List<String>): Set<Held> {
        held.getOrPut(holder) { mutableSetOf() } += environments.map { Held(analyzer, it) }
        val freed = mutableSetOf<Held>()
        while (held.size > limit) {
            freed += held.remove(held.keys.first()).orEmpty()
            displaced++
        }
        return unheld(freed)
    }

    /** Takes from the agent session [holder] what it holds, and returns the compiler sessions nothing holds any more. */
    @Synchronized
    fun release(holder: String): Set<Held> =
        unheld(held.remove(holder).orEmpty())

    private fun unheld(freed: Set<Held>): Set<Held> =
        if (freed.isEmpty()) freed else freed - held.values.flatten().toSet()
}

private const val INITIAL_CAPACITY = 16
private const val LOAD_FACTOR = 0.75f
