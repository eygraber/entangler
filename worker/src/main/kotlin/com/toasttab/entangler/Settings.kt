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
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal enum class Mode {
    ON,
    OFF,
}

/** Limits read from the environment at start, and the mode, which a file keeps from one worker to the next once someone sets it. */
internal class Settings(
    private val home: Home,
    environment: Map<String, String>
) {
    val editWait: Duration = Duration.ofMillis(environment["ENTANGLER_EDIT_WAIT_MS"]?.toLongOrNull() ?: 400)
    val stopWait: Duration = Duration.ofMillis(environment["ENTANGLER_STOP_WAIT_MS"]?.toLongOrNull() ?: 20_000)

    /** How long advice about Gradle tasks waits for the analyzers before nothing is said. */
    val taskWait: Duration = Duration.ofMillis(environment["ENTANGLER_TASK_WAIT_MS"]?.toLongOrNull() ?: 15_000)

    /** How many compiler sessions each type-aware analyzer keeps alive, one per module classpath. */
    val sessionLimit: Int = environment["ENTANGLER_SESSIONS"]?.toIntOrNull() ?: 12

    /** How long a compiler session may go unused before it is closed. */
    val sessionIdle: Duration = Duration.ofMinutes(environment["ENTANGLER_SESSION_IDLE_MINUTES"]?.toLongOrNull() ?: 30)

    /**
     * How long after its last event an agent session keeps the contents and analyses of its files in memory and the compiler
     * sessions it used alive.
     */
    val agentIdle: Duration = Duration.ofMinutes(environment["ENTANGLER_AGENT_IDLE_MINUTES"]?.toLongOrNull() ?: AGENT_IDLE_MINUTES)

    /** How many agent sessions keep the compiler sessions they used alive at once. */
    val agentLimit: Int = environment["ENTANGLER_AGENT_SESSIONS"]?.toIntOrNull()?.coerceAtLeast(1) ?: AGENT_SESSIONS

    /** How many times an analyzer repeats its first run on a Kotlin file, so the JVM compiles its code before the next changes arrive. */
    val warmUpRuns: Int = environment["ENTANGLER_WARM_UP_RUNS"]?.toIntOrNull() ?: 150

    /** How long the worker stays up with no event from any session. */
    val idleLimit: Duration = Duration.ofMinutes(environment["ENTANGLER_IDLE_MINUTES"]?.toLongOrNull() ?: 120)

    @Volatile
    private var current: Mode = home.mode.takeIf { it.exists() }?.readText()?.let(::named) ?: Mode.ON

    /** The mode last set, or [Mode.ON] when none was. */
    fun mode(): Mode =
        current

    /** Sets the mode to the one [requested] names, in any case, and returns it, or null when it names none. */
    fun mode(requested: String): Mode? {
        val mode = named(requested) ?: return null
        home.mode.parent.createDirectories()
        home.mode.writeText("${mode.name.lowercase()}\n")
        current = mode
        return mode
    }

    private fun named(text: String): Mode? =
        Mode.entries.firstOrNull { it.name == text.trim().uppercase() }
}

/**
 * Longer than an agent waits on one build or a person on one reply, and shorter than the 30 minutes after which an unused
 * compiler session is closed anyway.
 */
private const val AGENT_IDLE_MINUTES = 20L

/** A live session's compiler sessions hold 0.2 to 0.3 GB, so this many hold at most 2.4 GB of the default 4 GB heap. */
private const val AGENT_SESSIONS = 8
