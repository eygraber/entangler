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

package com.toasttab.entangler.bench

import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.medianOrNull

/** The middle of [values], the mean of the middle two when their number is even, and 0 when there are none. */
internal fun median(values: List<Double>): Double =
    values.medianOrNull() ?: 0.0

/** The value below which [fraction] of [values] lie, and 0 when there are none. */
internal fun percentile(values: List<Double>, fraction: Double): Double {
    val ordered = values.sorted()
    return if (ordered.isEmpty()) 0.0 else ordered[minOf(ordered.size - 1, (ordered.size * fraction).toInt())]
}

/** The median and the 90th percentile of [values] as `p50 / p90`, each with so many [digits] after the point. */
internal fun spread(values: List<Double>, digits: Int = 0): String =
    "${median(values).fixed(digits)} / ${percentile(values, P90).fixed(digits)}"

/** The entries with the highest counts first, those that tie in the order they were first counted, [limit] of them at most. */
internal fun <K> Map<K, Int>.mostCommon(limit: Int = Int.MAX_VALUE): List<Pair<K, Int>> =
    entries.sortedByDescending { it.value }.take(limit).map { it.key to it.value }

/** Adds [by] to the count of [key]. */
internal fun <K> MutableMap<K, Int>.count(key: K, by: Int = 1) {
    merge(key, by, Int::plus)
}

internal const val P90 = 0.9
internal const val P99 = 0.99
internal const val MICROS_PER_MILLI = 1000.0
internal const val KB_PER_MB = 1024
