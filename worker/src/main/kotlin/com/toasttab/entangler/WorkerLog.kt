package com.toasttab.entangler

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

/** The worker's log: a line with the time for whatever is worth knowing afterwards. */
internal class WorkerLog(
    private val file: Path
) {
    fun line(message: String) {
        Files.writeString(file, "${Instant.now()} $message\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    /** Logs [failure] with its root cause and the frames that threw it. */
    fun failure(where: String, failure: Throwable) {
        val cause = generateSequence(failure) { it.cause }.last()
        line("error in $where: $failure; cause: $cause; at ${cause.stackTrace.take(FRAMES).joinToString(" < ")}")
    }
}

private const val FRAMES = 6
