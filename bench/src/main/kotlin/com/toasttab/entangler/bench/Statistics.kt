package com.toasttab.entangler.bench

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration

/** The middle of [values], the mean of the middle two when their number is even, and 0 when there are none. */
internal fun median(values: List<Double>): Double {
    val ordered = values.sorted()
    val middle = ordered.size / 2
    return when {
        ordered.isEmpty() -> 0.0
        ordered.size % 2 == 1 -> ordered[middle]
        else -> (ordered[middle - 1] + ordered[middle]) / 2
    }
}

/** The value below which [fraction] of [values] lie, and 0 when there are none. */
internal fun percentile(values: List<Double>, fraction: Double): Double {
    val ordered = values.sorted()
    return if (ordered.isEmpty()) 0.0 else ordered[minOf(ordered.size - 1, (ordered.size * fraction).toInt())]
}

/** The median and the 90th percentile of [values] as `p50 / p90`, each with so many [digits] after the point. */
internal fun spread(values: List<Double>, digits: Int = 0): String =
    "${median(values).fixed(digits)} / ${percentile(values, P90).fixed(digits)}"

/** The number with so many [digits] after the point, rounded to the nearest and to the even one of two that are as near. */
internal fun Double.fixed(digits: Int): String =
    if (isFinite()) BigDecimal(this).setScale(digits, RoundingMode.HALF_EVEN).toPlainString() else toString()

/** The entries with the highest counts first, those that tie in the order they were first counted, [limit] of them at most. */
internal fun <K> Map<K, Int>.mostCommon(limit: Int = Int.MAX_VALUE): List<Pair<K, Int>> =
    entries.sortedByDescending { it.value }.take(limit).map { it.key to it.value }

/** Adds [by] to the count of [key]. */
internal fun <K> MutableMap<K, Int>.count(key: K, by: Int = 1) {
    merge(key, by, Int::plus)
}

/** Runs [block] and returns how many milliseconds it took, with what it returned. */
internal inline fun <T> timed(block: () -> T): Pair<Double, T> {
    val began = System.nanoTime()
    val result = block()
    return millisSince(began) to result
}

/** The milliseconds since `System.nanoTime()` read [began]. */
internal fun millisSince(began: Long): Double =
    (System.nanoTime() - began) / NANOS_PER_MILLI

/** Sleeps for [time], and not at all when it is zero or negative. */
internal fun pause(time: Duration) {
    if (time.isPositive) {
        Thread.sleep(time)
    }
}

/** A number of seconds, whole or not, as a duration. */
internal fun seconds(value: Double): Duration =
    Duration.ofNanos((value * NANOS_PER_SECOND).toLong())

internal const val P90 = 0.9
internal const val P99 = 0.99
internal const val MICROS_PER_MILLI = 1000.0
private const val NANOS_PER_MILLI = 1_000_000.0
private const val NANOS_PER_SECOND = 1_000_000_000.0
