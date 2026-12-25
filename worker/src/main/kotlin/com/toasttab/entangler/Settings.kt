package com.toasttab.entangler

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal enum class Mode {
    ON,
    OFF,
}

/** Limits read from the environment at start, and the mode, read from a file under `var/` at each use so it can change while running. */
internal class Settings(
    private val home: Home,
    environment: Map<String, String>
) {
    val editWaitMillis: Long = environment["ENTANGLER_EDIT_WAIT_MS"]?.toLongOrNull() ?: 400
    val stopWaitMillis: Long = environment["ENTANGLER_STOP_WAIT_MS"]?.toLongOrNull() ?: 20_000

    /** How long advice about Gradle tasks waits for the analyzers before nothing is said. */
    val taskWaitMillis: Long = environment["ENTANGLER_TASK_WAIT_MS"]?.toLongOrNull() ?: 15_000

    /** How many compiler sessions each type-aware analyzer keeps alive, one per module classpath. */
    val sessionLimit: Int = environment["ENTANGLER_SESSIONS"]?.toIntOrNull() ?: 12

    /** How long a compiler session may go unused before it is closed. */
    val sessionIdleMillis: Long = TimeUnit.MINUTES.toMillis(environment["ENTANGLER_SESSION_IDLE_MINUTES"]?.toLongOrNull() ?: 30)

    /** How long a result stays on disk after it was last used. */
    val resultTtlMillis: Long = TimeUnit.DAYS.toMillis(environment["ENTANGLER_RESULT_DAYS"]?.toLongOrNull() ?: 14)

    /** How long an hour of metrics is kept. */
    val metricDays: Long = environment["ENTANGLER_METRIC_DAYS"]?.toLongOrNull() ?: 400

    /**
     * How many analyses run at once. The default is a third more than the cores, so that when every core is busy a short analysis
     * shares one instead of waiting behind long ones.
     */
    val threads: Int = environment["ENTANGLER_THREADS"]?.toIntOrNull() ?: (Runtime.getRuntime().availableProcessors() * 4 / 3).coerceIn(2, 32)

    /** How many repository checks run at once. More than a few take the machine from sessions that are editing. */
    val repoCheckThreads: Int = environment["ENTANGLER_REPO_CHECK_THREADS"]?.toIntOrNull() ?: 8

    private val modes = Fresh<Path, Mode>(FRESH_MILLIS)

    /** The mode on disk, or [Mode.ON] when the file is missing or names no mode. */
    fun mode(): Mode =
        modes.get(home.mode) { file -> Mode.entries.firstOrNull { file.exists() && it.name == file.readText().trim().uppercase() } ?: Mode.ON }

    /** Sets the mode to the one [requested] names, in any case, and returns it, or null when it names none. */
    fun mode(requested: String): Mode? {
        val mode = Mode.entries.firstOrNull { it.name == requested.uppercase() } ?: return null
        home.mode.writeText("${mode.name.lowercase()}\n")
        modes.clear()
        return mode
    }
}
