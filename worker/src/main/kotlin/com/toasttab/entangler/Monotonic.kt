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
 * A clock reading that advances at a steady rate without jumps. Only differences between readings represent elapsed time.
 */
@Suppress("ForbiddenMethodCall/clock")
internal fun monotonic(): Duration =
    Duration.ofNanos(System.nanoTime())

/** The duration in whole microseconds, the unit the event log and the stats keep. */
internal fun Duration.toMicros(): Long =
    toNanos() / NANOS_PER_MICRO

private const val NANOS_PER_MICRO = 1_000

/** Microseconds per millisecond, for displaying stored microseconds as milliseconds. */
internal const val MICROS_PER_MILLI = 1_000.0
