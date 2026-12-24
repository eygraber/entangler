package com.toasttab.entangler

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText

internal enum class Mode {
    ON,

    /** Analyze and record, but tell the agent nothing. */
    SHADOW,
    OFF,
}

/** How a type-aware analyzer is run. */
internal enum class EnginePath {
    /** Compiler sessions that stay alive between requests, with the analyzer's command-line entry point as the fallback. */
    BRIDGE,

    /** The analyzer's command-line entry point, which is what its Gradle plugin calls. */
    CLI,

    /** Both, reporting any difference. The command-line answer is the one used. */
    VERIFY,
}

/** Limits read from the environment at start, and switches read from files under `var/` at each use so they can change while running. */
internal class Settings(private val home: Home, environment: Map<String, String>) {
    val editWaitMillis: Long = environment["ENTANGLER_EDIT_WAIT_MS"]?.toLongOrNull() ?: 400
    val stopWaitMillis: Long = environment["ENTANGLER_STOP_WAIT_MS"]?.toLongOrNull() ?: 20_000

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

    /** How long one thread stays busy after each hook event to keep the processor at full speed. Zero, the default, never does. */
    val keepWarmMillis: Long = TimeUnit.SECONDS.toMillis(environment["ENTANGLER_KEEP_WARM_SECONDS"]?.toLongOrNull() ?: 0)

    private val switches = Fresh<Path, String>(FRESH_MILLIS)

    /** Makes the next read of every switch see what is on disk now. */
    fun refresh() {
        switches.clear()
    }

    fun mode(): Mode =
        read(home.mode, Mode.entries) ?: Mode.ON

    fun detektPath(): EnginePath =
        read(home.detektPath, EnginePath.entries) ?: EnginePath.BRIDGE

    fun lintPath(): EnginePath =
        read(home.lintPath, EnginePath.entries) ?: EnginePath.BRIDGE

    private fun <T : Enum<T>> read(file: Path, values: List<T>): T? {
        val name = switches.get(file) { if (it.exists()) it.readText().trim().uppercase() else "" }
        return values.firstOrNull { it.name == name }
    }
}
