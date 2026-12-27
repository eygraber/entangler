package com.toasttab.entangler.client

import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** How a process ended and what it wrote to its output and to its error stream. */
data class Ran(
    val status: Int,
    val output: String,
    val errors: String,
)

/**
 * Runs [command] in [directory], by default this process's own, with [input] as all it can read, and waits for it to end.
 * A command may leave input unread.
 * Throws when it takes longer than [limit].
 */
fun run(command: List<String>, directory: Path? = null, limit: Duration? = null, input: String = ""): Ran {
    val process = ProcessBuilder(command).directory(directory?.toFile()).start()
    val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
    val errors = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().decodeToString() }
    try {
        process.outputStream.use { it.write(input.toByteArray()) }
    } catch (_: IOException) {
        // The command ended or closed its input before reading all of it.
    }
    if (limit == null) {
        process.waitFor()
    } else if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly()
        error("${command.first()} did not end within $limit")
    }
    return Ran(process.exitValue(), output.get(), errors.get())
}

/** What [command] printed, run as [run] does. Throws when it fails. */
fun succeed(command: List<String>, directory: Path? = null): String {
    val ran = run(command, directory)
    check(ran.status == 0) { "${command.joinToString(" ")} ended with ${ran.status}:\n${ran.errors}" }
    return ran.output
}
