package com.toasttab.entangler.bench

import java.time.Duration

/** The time as the benchmarks measure it and wait for it. */
internal interface Time {
    /** A reading, in nanoseconds, of a clock that only goes forward. */
    fun nanos(): Long

    /** Waits for [time], and not at all when it is zero or negative. */
    fun pause(time: Duration)
}

/** This machine's time. */
internal object SystemTime : Time {
    override fun nanos(): Long =
        System.nanoTime()

    override fun pause(time: Duration) {
        if (time.isPositive) {
            Thread.sleep(time)
        }
    }
}

/** Runs [block] and returns how many milliseconds it took, with what it returned. */
internal inline fun <T> Time.timed(block: () -> T): Pair<Double, T> {
    val began = nanos()
    val result = block()
    return millisSince(began) to result
}

/** The milliseconds since [Time.nanos] read [began]. */
internal fun Time.millisSince(began: Long): Double =
    (nanos() - began) / NANOS_PER_MILLI

/** A number of seconds, whole or not, as a duration. */
internal fun seconds(value: Double): Duration =
    Duration.ofNanos((value * NANOS_PER_SECOND).toLong())

private const val NANOS_PER_MILLI = 1_000_000.0
private const val NANOS_PER_SECOND = 1_000_000_000.0
