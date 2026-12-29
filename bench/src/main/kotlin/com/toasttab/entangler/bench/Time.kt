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
    @Suppress("ForbiddenMethodCall/clock")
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
