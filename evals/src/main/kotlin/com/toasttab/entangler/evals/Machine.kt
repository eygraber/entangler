package com.toasttab.entangler.evals

import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.objects
import com.toasttab.entangler.client.run
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText

/** How a timed command ended, what it wrote to its output and error stream together, and how long it ran. */
internal data class Outcome(
    val code: Int,
    val output: String,
    val seconds: Double,
)

/** An event a harness printed, and how many seconds into its session. */
internal data class Timed(
    val at: Double,
    val event: JsonObject,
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
     * Runs the agent that [words] start in [directory] with [environment], and reads the events it prints as they come, so
     * that each can be timed. Ends the agent at the first event after [limit].
     */
    fun session(words: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Ended

    /** Starts this program again with [arguments] and its output added to [log]. Returns what waits for it and gives its exit status. */
    fun again(arguments: List<String>, log: Path): () -> Int

    /** Does [action] now and then every [period] in the background, until what it returns is closed. */
    fun every(period: Duration, action: () -> Unit): AutoCloseable
}

/** What [command] printed, run as [Machine.run] does. Throws when it fails. */
internal fun Machine.succeed(command: List<String>, directory: Path?): String {
    val ran = run(command, directory)
    check(ran.status == 0) { "${command.joinToString(" ")} ended with ${ran.status}:\n${ran.errors}" }
    return ran.output
}

/** This machine. */
internal object Host : Machine {
    override val environment: Map<String, String> = System.getenv()
    override val home: String = System.getenv("HOME") ?: System.getProperty("user.home")
    override val own: String = ProcessHandle.current().pid().toString()

    override fun now(): Instant =
        Instant.now()

    override fun load(): Double =
        ManagementFactory.getOperatingSystemMXBean().systemLoadAverage

    override fun pause(time: Duration) =
        Thread.sleep(time)

    override fun run(command: List<String>, directory: Path?): Ran =
        run(command, directory, null)

    override fun timed(command: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Outcome {
        val started = Instant.now()
        val output = Files.createTempFile("evals", ".out")
        try {
            val process = builder(
                command,
                directory,
                environment
            ).redirectInput(NOTHING).redirectErrorStream(true).redirectOutput(output.toFile()).start()
            val ended = process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)
            if (!ended) {
                process.destroyForcibly()
            }
            return Outcome(if (ended) process.exitValue() else TIMED_OUT, output.readText(), since(started))
        } finally {
            output.deleteIfExists()
        }
    }

    override fun session(words: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Ended {
        val started = Instant.now()
        val process = builder(words, directory, environment).redirectInput(NOTHING).start()
        val errors = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().decodeToString() }
        val events = mutableListOf<Timed>()
        var killed = false
        process.inputStream.bufferedReader().use { reader ->
            for (line in reader.lineSequence()) {
                objects(sequenceOf(line)).forEach { events.add(Timed(since(started), it)) }
                if (since(started) > limit.toMillis() / MILLIS) {
                    killed = true
                    break
                }
            }
        }
        if (killed || !process.waitFor(GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
            killed = true
            process.destroyForcibly().waitFor()
        }
        return Ended(events, since(started), if (killed) KILLED else process.exitValue(), errors.get().takeLast(ERRORS_KEPT))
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
        Duration.between(started, Instant.now()).toNanos() / NANOS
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
private const val MILLIS = 1e3
