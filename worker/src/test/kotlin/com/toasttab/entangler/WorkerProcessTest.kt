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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.readText

private const val MAIN = "com.toasttab.entangler.MainKt"
private const val USAGE = "usage: serve <installation>, started by bin/entangle, which names the port and the directories\n"
private const val SETTINGS = "ENTANGLER_"

/** How a worker's process ended: its id, its exit status and what it printed to its error stream. */
private class Ended(
    val pid: Long,
    val exit: Int,
    val errors: String
)

/**
 * The worker's own program, started in a JVM like this one as the launcher starts it: told its port and its directories, which
 * are all inside an installation of the test's own, as is the home of whoever runs it. The installation's path is short enough
 * for the worker's socket.
 */
@Timeout(120)
class WorkerProcessTest {
    private val installation = Files.createTempDirectory(Path.of("/tmp"), "worker").toRealPath()

    @AfterEach
    fun remove() {
        installation.toFile().deleteRecursively()
    }

    /** What the launcher names to the worker it starts on [port]. */
    private fun named(port: Int): Map<String, String> =
        mapOf("PORT" to "$port", "LOGS" to "$installation/logs", "CACHE" to "$installation/cache", "RUNTIME" to "$installation/run") +
            ("CONFIG" to "$installation/config")

    /** Runs the worker's program with [arguments] and with [settings] as all of entangler's that its environment has, until it ends. */
    private fun worker(settings: Map<String, String>, vararg arguments: String): Ended {
        val java = ProcessHandle.current().info().command().orElse("java")
        val options = ManagementFactory.getRuntimeMXBean().inputArguments + "-Duser.home=$installation"
        val command = listOf(java) + options + listOf("-classpath", System.getProperty("java.class.path"), MAIN) + arguments
        val builder = ProcessBuilder(command).redirectInput(File("/dev/null")).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        builder.environment().keys.removeIf { it.startsWith(SETTINGS) }
        builder.environment() += settings.mapKeys { SETTINGS + it.key } + ("HOME" to "$installation")
        val process = builder.start()
        val errors = process.errorStream.readAllBytes().decodeToString()
        return Ended(process.pid(), process.waitFor(), errors)
    }

    @Test
    fun `a worker with no time to idle serves, tells the launcher what harnesses give their hooks, and ends by itself`() {
        val port = ServerSocket(0).use { it.localPort }

        val ended = worker(named(port) + ("IDLE_MINUTES" to "0"), "serve", "$installation")

        assertThat(ended.exit).isEqualTo(0)
        assertThat(installation.resolve("logs/worker.log").readLines().map { it.substringAfter(' ') })
            .containsExactly("ready pid=${ended.pid} port=$port", "idle exit")
            .inOrder()
        assertThat(installation.resolve("run/given").readText()).isEqualTo("DEVIN_PROJECT_DIR devin\n")
        assertThat(Files.getPosixFilePermissions(installation.resolve("run")).map { it.name })
            .containsExactly("OWNER_READ", "OWNER_WRITE", "OWNER_EXECUTE")
        assertThat(installation.resolve("run/worker.sock").exists()).isFalse()
    }

    @Test
    fun `a worker whose port something else listens on says so, with what to do about it, and ends with 1`() {
        val taken = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = taken.localPort

        val ended = taken.use { worker(named(port), "serve", "$installation") }

        assertThat(ended.exit).isEqualTo(1)
        assertThat(ended.errors)
            .contains(
                "entangler: port $port is taken, perhaps by another installation's worker. Stop that, or name another port in ENTANGLER_PORT.\n"
            )
        assertThat(installation.resolve("logs/worker.log").readText()).contains(" error in http listener: java.net.BindException")
        assertThat(installation.resolve("run/worker.sock").exists()).isFalse()
    }

    @Test
    fun `a worker started with no installation, or without what the launcher names to it, says how it is started and ends with 2`() {
        val unasked = worker(named(1))
        val unnamed = worker(emptyMap(), "serve", "$installation")
        val portless = worker(named(1) - "PORT", "serve", "$installation")

        assertThat(listOf(unasked, unnamed, portless).map { it.exit }).containsExactly(2, 2, 2)
        assertThat(listOf(unasked, unnamed, portless).filterNot { it.errors.endsWith(USAGE) }).isEmpty()
        assertThat(installation.listDirectoryEntries()).isEmpty()
    }
}
