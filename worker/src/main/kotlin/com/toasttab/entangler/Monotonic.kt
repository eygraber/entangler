package com.toasttab.entangler

import java.time.Duration

/**
 * A reading of the clock that runs at a steady rate and never jumps, as the time of day can. Only the difference between two
 * readings means anything: how long passed between them.
 */
internal fun monotonic(): Duration =
    Duration.ofNanos(System.nanoTime())

/** The duration in whole microseconds, the unit the event log and the stats keep. */
internal fun Duration.toMicros(): Long =
    toNanos() / NANOS_PER_MICRO

private const val NANOS_PER_MICRO = 1_000

/** How many microseconds a millisecond has, for showing as milliseconds what is kept in microseconds. */
internal const val MICROS_PER_MILLI = 1_000.0
