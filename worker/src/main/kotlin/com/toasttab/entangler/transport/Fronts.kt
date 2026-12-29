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

package com.toasttab.entangler.transport

import com.github.benmanes.caffeine.cache.Caffeine
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.McpTool
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.readJsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The worker's three front doors. A harness's hooks post events over loopback HTTP, or call an MCP tool over a long-lived socket
 * connection, or run the launcher, which uses a line protocol on the same socket, as benchmarks do.
 *
 * Line protocol requests: `HOOK <harness>` followed by the event's JSON, `CMD <words>`, where words after a tab are separated by
 * tabs, and `CHECK <content bytes> <path>` followed by content to analyze as if it were the file at that path. The reply to a
 * request whose line starts with `ASK` and a space ends with [END], so that its reader can tell a whole reply, even an empty one,
 * from a connection that closed before the reply was written.
 *
 * @param harnesses the harnesses whose events are taken
 * @param check analyzes content for a path and returns the timings as JSON
 * @param connections told each time an MCP connection opens or closes
 */
internal class Fronts(
    harnesses: List<Harness>,
    private val hook: (Event) -> Answer,
    private val admin: (List<String>) -> String,
    private val check: (String, String) -> String,
    private val connections: () -> Unit,
    private val onError: (String, Throwable) -> Unit,
) : AutoCloseable {
    private val handlers = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("front-", 1).factory())
    private val byName = harnesses.associateBy { it.name }

    /** The marked events of the last few seconds, by harness, session, agent, moment and mark. */
    private val recent = Caffeine.newBuilder().expireAfterWrite(REPEATED_WITHIN).build<List<Any?>, Unit>()

    /** The harness whose hooks call the MCP tool. A call does not say which harness it comes from. */
    private val caller = harnesses.firstOrNull { harness -> harness.setup.hooks.any { it.handler is McpTool } }

    /** Open MCP connections. Each one is a live session of the harness whose hooks call the tool. */
    val mcpConnections = AtomicInteger()

    /** The port listened on for HTTP, or null while none is. */
    @Volatile
    var httpPort: Int? = null
        private set

    @Volatile
    private var closed = false

    @Volatile
    private var unix: ServerSocketChannel? = null

    @Volatile
    private var http: HttpServer? = null

    fun listenUnix(socket: Path) {
        Files.deleteIfExists(socket)
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(UnixDomainSocketAddress.of(socket))
        unix = server
        Thread.ofVirtual().name("unix-accept").start {
            try {
                while (true) {
                    val channel = server.accept()
                    handlers.execute {
                        try {
                            channel.use { serve(BufferedInputStream(Channels.newInputStream(it)), Channels.newOutputStream(it)) }
                        } catch (failure: Exception) {
                            if (!closed) {
                                onError("unix connection", failure)
                            }
                        }
                    }
                }
            } catch (failure: Exception) {
                if (!closed) {
                    throw failure
                }
            }
        }
    }

    /** Stops listening and ends the connections being served. Nothing that ends because of it is reported as an error. */
    override fun close() {
        closed = true
        unix?.close()
        http?.stop(0)
        handlers.shutdownNow()
    }

    /**
     * Listens on loopback for the hook events a harness posts, each to the path that ends in its name.
     *
     * @param port the port to listen on, or 0 for any free one
     */
    fun listenHttp(port: Int) {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 64)
        val bound = server.address.port
        server.executor = handlers
        server.createContext(HOOK_PATH) { exchange ->
            try {
                val harness = byName[exchange.requestURI.path.removePrefix(HOOK_PATH)]
                if (harness == null || !permitted(exchange, bound)) {
                    exchange.sendResponseHeaders(403, -1)
                    return@createContext
                }
                val payload = HookPayload.read(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
                val reply = (payload?.let { answer(harness, it) } ?: NOTHING).toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            } finally {
                exchange.close()
            }
        }
        server.start()
        http = server
        httpPort = bound
    }

    /**
     * Only a local client that is not a browser page may post events. A page's request names its origin, cannot carry JSON
     * without asking first, or names a host other than this one.
     */
    private fun permitted(exchange: HttpExchange, port: Int): Boolean =
        exchange.requestMethod == "POST" &&
            exchange.requestHeaders.getFirst("Origin") == null &&
            exchange.requestHeaders.getFirst("Content-Type")?.startsWith("application/json") == true &&
            exchange.requestHeaders.getFirst("Host") in setOf("127.0.0.1:$port", "localhost:$port")

    private fun serve(input: InputStream, output: OutputStream) {
        input.mark(1)
        val first = input.read()
        input.reset()
        if (first == '{'.code) {
            mcpConnections.incrementAndGet()
            connections()
            try {
                serveMcp(input, output)
            } finally {
                mcpConnections.decrementAndGet()
                connections()
            }
            return
        }
        val request = readLine(input)
        val ended = request.startsWith(ASK)
        val line = request.removePrefix(ASK)
        val words = line.split(' ').filter { it.isNotEmpty() }
        val reply =
            when (words.firstOrNull()) {
                "HOOK" -> hookLine(line, input)
                "CMD" -> admin(arguments(line))
                "CHECK" -> checkContent(line, input)
                else -> ""
            }
        output.write((if (ended) reply + END else reply).toByteArray())
        output.flush()
    }

    /**
     * The words of a command. Spaces separate them up to the first tab and tabs from there on, so that a word sent after a tab,
     * as the launcher sends a path, may hold a space.
     */
    private fun arguments(line: String): List<String> {
        val parts = line.removePrefix("CMD").split('\t')
        return parts.first().split(' ').filter { it.isNotEmpty() } + parts.drop(1)
    }

    private fun serveMcp(input: InputStream, output: OutputStream) {
        while (true) {
            val message = McpRequest.read(readJsonObject(input) ?: return) ?: continue
            val id = message.id ?: continue
            val result =
                when (message.method) {
                    "initialize" ->
                        mcpResult(
                            McpInitialized(
                                message.params?.protocolVersion ?: "2025-03-26",
                                McpCapabilities(emptyMap()),
                                McpServer("entangler", "1"),
                            )
                        )

                    "ping" -> mcpResult(emptyMap<String, String>())

                    "tools/list" ->
                        mcpResult(
                            McpTools(listOf(McpToolListed(MCP_TOOL, MCP_TOOL_DESCRIPTION, McpSchema("object", additionalProperties = true))))
                        )

                    "tools/call" -> {
                        val reply = message.params?.arguments?.let(HookPayload::read)?.let { answer(caller, it) } ?: NOTHING
                        mcpResult(McpCalled(listOf(McpContent("text", reply)), isError = false))
                    }

                    else -> null
                }
            output.write((McpResponse.to(id, result).line() + "\n").toByteArray())
            output.flush()
        }
    }

    private fun checkContent(line: String, input: InputStream): String {
        val header = line.removePrefix("CHECK").trim()
        val length = header.substringBefore(' ').toIntOrNull() ?: return ""
        return check(header.substringAfter(' '), input.readNBytes(length).toString(Charsets.UTF_8))
    }

    private fun hookLine(line: String, input: InputStream): String {
        val parts = line.removePrefix("HOOK").trimStart().split('\t', limit = 2)
        val harness = byName[parts.firstOrNull()]
        val cwd = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
        val payload = readJsonObject(input)?.let(HookPayload::read) ?: return NOTHING
        return answer(harness, if (payload.cwd == null) payload.copy(cwd = cwd) else payload)
    }

    /** Whether [event] carries a mark and one with that mark was told for its harness, session, agent and moment a moment ago. */
    private fun repeated(event: Event): Boolean {
        val mark = event.mark ?: return false
        val told = listOf(event.harness.name, event.session, event.agent, event.moment, mark)
        return recent.asMap().putIfAbsent(told, Unit) != null
    }

    /** A hook must never fail the harness, so any error becomes an empty reply, as does an event the harness makes nothing of. */
    private fun answer(harness: Harness?, payload: HookPayload): String =
        try {
            harness?.event(payload)?.takeUnless(::repeated)?.let { harness.reply(it, hook(it)) } ?: NOTHING
        } catch (failure: Exception) {
            onError("hook", failure)
            NOTHING
        }

    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0 || byte == '\n'.code) {
                return line.toString(Charsets.UTF_8)
            }
            line.write(byte)
        }
    }
}

/** What starts the line of a request whose reply is to end with [END]. */
internal const val ASK = "ASK "

/** The line that ends the reply to a request that starts with [ASK]: the record separator alone. */
internal const val END = "\u001E\n"

internal const val MCP_TOOL = "static_analysis"
private const val MCP_TOOL_DESCRIPTION = "Receives a hook event and returns the hook's JSON output. Called by hooks, not by the model."

/** The path a harness posts its hook events to, followed by its name. */
internal const val HOOK_PATH = "/hook/"

/** How long after a marked event another with its mark is the same event told again. Two hooks for one event run together. */
private val REPEATED_WITHIN = Duration.ofSeconds(5)
