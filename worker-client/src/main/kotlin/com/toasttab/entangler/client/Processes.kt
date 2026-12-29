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

package com.toasttab.entangler.client

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText

/** How a process ended, its exit [status], and what it wrote to its [output] and to its error stream, [errors]. */
data class Ran(
    val status: Int,
    val output: String,
    val errors: String,
)

/** A command that was ended for outlasting its limit, with the [output] it had written when that is known. */
class TimedOut(
    message: String,
    val output: String,
    internal val ended: ProcessHandle,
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
): Ran =
    run(command, directory, limit, input, environment, merged) { process, time -> process.waitFor(time.toMillis(), TimeUnit.MILLISECONDS) }

/** Runs [command] as [run] does, with [within] to wait for it to end and say whether it did within its limit. */
internal fun run(
    command: List<String>,
    directory: Path?,
    limit: Duration?,
    input: String,
    environment: Map<String, String>?,
    merged: Boolean,
    within: (Process, Duration) -> Boolean,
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
        val apart =
            if (file == null) {
                listOf(process.inputStream, process.errorStream).map { CompletableFuture.supplyAsync { it.readAllBytes().decodeToString() } }
            } else {
                null
            }
        try {
            process.outputStream.use { it.write(input.toByteArray()) }
        } catch (_: IOException) {
            // The command ended or closed its input before reading all of it.
        }
        if (limit == null) {
            process.waitFor()
        } else if (!within(process, limit)) {
            process.destroyForcibly()
            throw TimedOut("${command.first()} did not end within $limit", file?.readText().orEmpty(), process.toHandle())
        }
        val (output, errors) = apart?.map { it.get() } ?: listOf(file?.readText().orEmpty(), "")
        return Ran(process.exitValue(), output, errors)
    } finally {
        file?.deleteIfExists()
    }
}

/** What the command printed. Throws when it failed, naming the [command] it ran. */
fun Ran.orFail(command: List<String>): String {
    check(status == 0) { "${command.joinToString(" ")} ended with $status:\n$errors" }
    return output
}
