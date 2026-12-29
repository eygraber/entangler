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

import java.time.Duration

/**
 * A reading of the clock that runs at a steady rate and never jumps, as the time of day can. Only the difference between two
 * readings means anything: how long passed between them.
 */
@Suppress("ForbiddenMethodCall/clock")
internal fun monotonic(): Duration =
    Duration.ofNanos(System.nanoTime())

/** The duration in whole microseconds, the unit the event log and the stats keep. */
internal fun Duration.toMicros(): Long =
    toNanos() / NANOS_PER_MICRO

private const val NANOS_PER_MICRO = 1_000

/** How many microseconds a millisecond has, for showing as milliseconds what is kept in microseconds. */
internal const val MICROS_PER_MILLI = 1_000.0
