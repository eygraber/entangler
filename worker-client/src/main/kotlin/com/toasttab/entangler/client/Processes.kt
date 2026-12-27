package com.toasttab.entangler.client

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText

/** How a process ended and what it wrote to its output and to its error stream. */
data class Ran(
    val status: Int,
    val output: String,
    val errors: String,
)

/** A command that was ended for outlasting its limit, with the [output] it had written when that is known. */
class TimedOut(
    message: String,
    val output: String
) : IllegalStateException(message)

/**
 * Runs [command] in [directory], by default this process's own, with [input] as all it can read, and waits for it to end.
 * A command may leave input unread. It gets this process's environment, or [environment] alone when one is given.
 * When [merged], its error stream goes to its output in the order written, through a file, so that a process the command
 * leaves running cannot keep the output open.
 * Throws [TimedOut] when it takes longer than [limit].
 */
fun run(
    command: List<String>,
    directory: Path? = null,
    limit: Duration? = null,
    input: String = "",
    environment: Map<String, String>? = null,
    merged: Boolean = false,
): Ran {
    val file = if (merged) Files.createTempFile("run", ".out") else null
    try {
        val builder = ProcessBuilder(command).directory(directory?.toFile())
        if (environment != null) {
            builder.environment().clear()
            builder.environment().putAll(environment)
        }
        if (file != null) {
            builder.redirectErrorStream(true).redirectOutput(file.toFile())
        }
        val process = builder.start()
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
            throw TimedOut("${command.first()} did not end within $limit", file?.readText().orEmpty())
        }
        return Ran(process.exitValue(), file?.readText() ?: output.get(), errors.get())
    } finally {
        file?.deleteIfExists()
    }
}

/** What [command] printed, run as [run] does. Throws when it fails. */
fun succeed(command: List<String>, directory: Path? = null): String {
    val ran = run(command, directory)
    check(ran.status == 0) { "${command.joinToString(" ")} ended with ${ran.status}:\n${ran.errors}" }
    return ran.output
}
