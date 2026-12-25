package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.transport.Fronts
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories

private const val STOP = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val BLOCK = """{"decision":"block","reason":"r"}"""
private const val SAID = "said\n"

/** How a run of the launcher ended. */
private class Ran(
    val output: String,
    val errors: String,
    val exit: Int
)

/**
 * The launcher in an installation of its own, short enough in its path for the socket, with nothing built in it. The worker it
 * finds, when one listens, is the test's.
 */
@Timeout(60)
class LauncherTest {
    private val home = Files.createTempDirectory(Path.of("/tmp"), "launcher").toRealPath()
    private val launcher = home.resolve("bin").createDirectories().resolve("entangle")
    private val elsewhere = Files.createTempDirectory("elsewhere").toRealPath()
    private val events = CopyOnWriteArrayList<HookEvent>()
    private val commands = CopyOnWriteArrayList<List<String>>()

    /** What the worker answers a ping with, which a worker answers with its process id. */
    @Volatile
    private var pinged = SAID
    private val worker =
        Fronts(
            hook = {
                events += it
                BLOCK
            },
            admin = {
                commands += it
                if (it == listOf("ping")) pinged else SAID
            },
            check = { _, _ -> "" },
            onError = { _, failure -> throw failure },
        )

    init {
        Files.copy(Path.of(System.getProperty("entangler.launcher")), launcher)
        launcher.toFile().setExecutable(true)
    }

    @AfterEach
    fun remove() {
        listOf(home, elsewhere).forEach { it.toFile().deleteRecursively() }
    }

    private fun listen() {
        worker.listenUnix(home.resolve("var/run").createDirectories().resolve("worker.sock"))
    }

    /** Runs the launcher in [elsewhere] with [words], sending it [input]. */
    private fun run(input: String, vararg words: String): Ran {
        val builder = ProcessBuilder(listOf(launcher.toString()) + words).directory(elsewhere.toFile())
        builder.environment().remove("PWD")
        val process = builder.start()
        process.outputStream.use { it.write(input.toByteArray()) }
        val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        val errors = process.errorStream.readAllBytes().toString(Charsets.UTF_8)
        return Ran(output, errors, process.waitFor())
    }

    @Test
    fun `a hook's event reaches the worker for its harness, and the reply is printed`() {
        listen()

        val ran = run(STOP, "hook", "codex")

        assertThat(ran.output).isEqualTo("$BLOCK\n")
        assertThat(ran.exit).isEqualTo(0)
        assertThat(events.map { "${it.harness} ${it.name} ${it.session}" }).containsExactly("codex Stop s")
    }

    @Test
    fun `a hook with no worker to reach and none to start says nothing and does not fail`() {
        val ran = run(STOP, "hook", "claude")

        assertThat(ran.output).isEqualTo("{}\n")
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
    }

    @Test
    fun `files to check or format are named by their absolute paths`() {
        listen()

        listOf("check", "format").forEach { assertThat(run("", it, "a/B.kt", "/abs/C.kt").output).isEqualTo(SAID) }

        assertThat(commands).containsExactly(
            listOf("check", "$elsewhere/a/B.kt", "/abs/C.kt"),
            listOf("format", "$elsewhere/a/B.kt", "/abs/C.kt"),
        ).inOrder()
    }

    @Test
    fun `a path with a space in it reaches the worker as one word`() {
        listen()

        run("", "check", "a b/One.kt", "/c d/Two.kt")
        run("", "sync", "e f")

        assertThat(commands).containsExactly(
            listOf("check", "$elsewhere/a b/One.kt", "/c d/Two.kt"),
            listOf("sync", "$elsewhere/e f"),
        ).inOrder()
    }

    @Test
    fun `a path with a tab or a line break in it is refused, since it would reach the worker as more than one`() {
        listen()

        val tabbed = run("", "format", "a\t/other/checkout/B.kt")
        val broken = run("", "check", "a\nb.kt")

        assertThat(tabbed.exit).isEqualTo(2)
        assertThat(tabbed.errors).startsWith("entangler: a path with a tab or a line break in it cannot be sent to the worker")
        assertThat(broken.exit).isEqualTo(2)
        assertThat(commands).isEmpty()
    }

    @Test
    fun `a sync is of the current directory or of a path relative to it`() {
        listen()

        run("", "sync")
        run("", "sync", "sub")
        run("", "sync", "/abs")

        assertThat(commands).containsExactly(
            listOf("sync", "$elsewhere"),
            listOf("sync", "$elsewhere/sub"),
            listOf("sync", "/abs"),
        ).inOrder()
    }

    @Test
    fun `other commands reach the worker as they were typed, and none asks for help`() {
        listen()

        run("", "mode", "off")
        run("")

        assertThat(commands).containsExactly(listOf("mode", "off"), listOf("help")).inOrder()
    }

    @Test
    fun `starting leaves a worker that answers alone`() {
        listen()

        val ran = run("", "start")

        assertThat(ran.exit).isEqualTo(0)
        assertThat(ran.errors).isEmpty()
        assertThat(commands).containsExactly(listOf("ping"))
    }

    @Test
    fun `a command with no worker and nothing built says how to build`() {
        val ran = run("", "status")

        assertThat(ran.errors).isEqualTo("entangler: not built yet. Run: $launcher build\n")
        assertThat(ran.exit).isEqualTo(1)
    }

    @Test
    fun `stopping asks the worker to stop and ends its process when it stays`() {
        val stays = ProcessBuilder("sleep", "60").start()
        pinged = "${stays.pid()}\n"
        listen()

        val ran = run("", "stop")

        assertThat(ran.exit).isEqualTo(0)
        assertThat(ran.output + ran.errors).isEmpty()
        assertThat(commands).containsExactly(listOf("ping"), listOf("stop")).inOrder()
        assertThat(stays.waitFor(5, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun `stopping a worker that names no process asks it to stop and signals nothing`() {
        listen()

        val ran = run("", "stop")

        assertThat(ran.exit).isEqualTo(0)
        assertThat(ran.output + ran.errors).isEmpty()
        assertThat(commands).containsExactly(listOf("ping"), listOf("stop")).inOrder()
    }

    @Test
    fun `stopping with no worker running does nothing`() {
        val ran = run("", "stop")

        assertThat(ran.output).isEmpty()
        assertThat(ran.errors).isEmpty()
        assertThat(ran.exit).isEqualTo(0)
    }
}
