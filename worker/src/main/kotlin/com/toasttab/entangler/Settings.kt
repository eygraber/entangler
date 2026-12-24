package com.toasttab.entangler

import java.nio.file.Path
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
    val sessionLimit: Int = environment["ENTANGLER_SESSIONS"]?.toIntOrNull() ?: 3

    fun mode(): Mode =
        read(home.mode, Mode.entries) ?: Mode.ON

    fun detektPath(): EnginePath =
        read(home.detektPath, EnginePath.entries) ?: EnginePath.BRIDGE

    fun lintPath(): EnginePath =
        read(home.lintPath, EnginePath.entries) ?: EnginePath.BRIDGE

    private fun <T : Enum<T>> read(file: Path, values: List<T>): T? =
        file.takeIf { it.exists() }?.readText()?.trim()?.uppercase()?.let { name -> values.firstOrNull { it.name == name } }
}
