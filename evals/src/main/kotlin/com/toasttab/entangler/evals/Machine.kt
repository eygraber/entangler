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

package com.toasttab.entangler.evals

import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.TimedOut
import com.toasttab.entangler.client.objects
import com.toasttab.entangler.client.run
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** How a timed command ended, what it wrote to its output and error stream together, and how long it ran. */
internal data class Outcome(
    val code: Int,
    val output: String,
    val seconds: Double,
)

/** An event a harness printed, and how many seconds into its session. A line of a session's transcript file. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class Timed(
    @EncodeDefault val at: Double = 0.0,
    @EncodeDefault val event: JsonObject = JsonObject(emptyMap()),
)

/** A session that ended: the events it printed, how long it ran, its exit status and the end of its error stream. */
internal data class Ended(
    val events: List<Timed>,
    val seconds: Double,
    val exit: Int,
    val errors: String,
)

/** The machine the evals run on: its clock, its load and the processes it runs. */
internal interface Machine {
    /** The environment processes are started with. */
    val environment: Map<String, String>

    /** The user's home directory. */
    val home: String

    /** The id of this process. */
    val own: String

    /** The time now. */
    fun now(): Instant

    /** The machine's load averaged over the last minute. */
    fun load(): Double

    /** Waits for [time]. */
    fun pause(time: Duration)

    /** Runs [command] in [directory], or in this process's own when null, with no input, and waits for it to end. */
    fun run(command: List<String>, directory: Path?): Ran

    /** Runs [command] in [directory] with [environment] and no input. Ends it with status [TIMED_OUT] when it takes longer than [limit]. */
    fun timed(command: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Outcome

    /**
     * Runs [command] in [directory] with [environment] and [input] as all it can read. Ends it with status [TIMED_OUT] when it
     * takes longer than [limit].
     */
    fun fed(command: List<String>, directory: Path, environment: Map<String, String>, input: String, limit: Duration): Ran

    /**
     * Runs the agent that [words] start in [directory] with [environment], and reads the events it prints as they come, so
     * that each can be timed. Ends the agent and the processes it started once [limit] has passed.
     */
    fun session(words: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Ended

    /** Starts this program again with [arguments] and its output added to [log]. Returns what waits for it and gives its exit status. */
    fun again(arguments: List<String>, log: Path): () -> Int

    /** Does [action] now and then every [period] in the background, until what it returns is closed. */
    fun every(period: Duration, action: () -> Unit): AutoCloseable
}

/** This machine. */
internal object Host : Machine {
    override val environment: Map<String, String> = System.getenv()
    override val home: String = System.getenv("HOME") ?: System.getProperty("user.home")
    override val own: String = ProcessHandle.current().pid().toString()

    @Suppress("ForbiddenMethodCall/clock")
    override fun now(): Instant =
        Instant.now()

    override fun load(): Double =
        ManagementFactory.getOperatingSystemMXBean().systemLoadAverage

    override fun pause(time: Duration) =
        Thread.sleep(time)

    override fun run(command: List<String>, directory: Path?): Ran =
        run(command, directory, null)

    override fun timed(command: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Outcome {
        val started = now()
        return try {
            val ran = run(command, directory, limit, environment = environment, merged = true)
            Outcome(ran.status, ran.output, since(started))
        } catch (ended: TimedOut) {
            Outcome(TIMED_OUT, ended.output, since(started))
        }
    }

    override fun fed(command: List<String>, directory: Path, environment: Map<String, String>, input: String, limit: Duration): Ran =
        try {
            run(command, directory, limit, input, environment)
        } catch (ended: TimedOut) {
            Ran(TIMED_OUT, ended.output, "")
        }

    override fun session(words: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Ended =
        session(words, directory, environment, GRACE) { end ->
            CompletableFuture.runAsync({ end() }, CompletableFuture.delayedExecutor(limit.toMillis(), TimeUnit.MILLISECONDS))
        }

    /**
     * Runs a session as [session] does, ending it when [overdue] runs what it is given, or when it has printed all it will and
     * runs on for [grace]. What [overdue] returns is cancelled when the session ends first.
     */
    internal fun session(
        words: List<String>,
        directory: Path,
        environment: Map<String, String>,
        grace: Duration,
        overdue: (() -> Unit) -> Future<*>
    ): Ended {
        val started = now()
        val process = builder(words, directory, environment).redirectInput(NOTHING).start()
        val errors = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().decodeToString() }
        val events = mutableListOf<Timed>()
        val killed = AtomicBoolean()

        fun end() {
            killed.set(true)
            process.descendants().forEach { it.destroyForcibly() }
            // Process.destroyForcibly closes the streams, with what the agent printed and nothing has read yet.
            process.toHandle().destroyForcibly()
        }
        val ending = overdue(::end)
        try {
            process.inputStream.bufferedReader().use { reader ->
                for (line in reader.lineSequence()) {
                    objects(sequenceOf(line)).forEach { events.add(Timed(since(started), it)) }
                    if (killed.get()) {
                        break
                    }
                }
            }
            if (!killed.get() && !process.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                end()
            }
        } finally {
            ending.cancel(false)
        }
        process.waitFor()
        return Ended(events, since(started), if (killed.get()) KILLED else process.exitValue(), errors.get().takeLast(ERRORS_KEPT))
    }

    override fun again(arguments: List<String>, log: Path): () -> Int {
        val java = ProcessHandle.current().info().command().orElse("java")
        val command =
            listOf(java) + ManagementFactory.getRuntimeMXBean().inputArguments +
                listOf("-classpath", System.getProperty("java.class.path"), MAIN) +
                arguments
        val output = ProcessBuilder.Redirect.appendTo(log.toFile())
        return ProcessBuilder(command).redirectInput(NOTHING).redirectErrorStream(true).redirectOutput(output).start()::waitFor
    }

    override fun every(period: Duration, action: () -> Unit): AutoCloseable {
        val repeating =
            thread(isDaemon = true) {
                try {
                    while (true) {
                        action()
                        Thread.sleep(period)
                    }
                } catch (_: InterruptedException) {
                }
            }
        return AutoCloseable { repeating.interrupt() }
    }

    private fun builder(command: List<String>, directory: Path, environment: Map<String, String>): ProcessBuilder {
        val builder = ProcessBuilder(command).directory(directory.toFile())
        builder.environment().clear()
        builder.environment().putAll(environment)
        return builder
    }

    private fun since(started: Instant): Double =
        Duration.between(started, now()).toNanos() / NANOS
}

/** The class a JVM is started with to run this program. */
internal const val MAIN = "com.toasttab.entangler.evals.MainKt"

/** The exit status of a timed command that was ended for taking too long. */
internal const val TIMED_OUT = 124

/** The exit status of a session that was ended. */
internal const val KILLED = -9
private val NOTHING = ProcessBuilder.Redirect.from(File("/dev/null"))
private val GRACE = Duration.ofSeconds(60)
private const val ERRORS_KEPT = 800
private const val NANOS = 1e9
