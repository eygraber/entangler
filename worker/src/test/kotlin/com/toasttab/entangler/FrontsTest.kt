package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.transport.MCP_TOOL
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.net.BindException
import java.net.InetAddress
import java.net.Socket
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private const val EVENT = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val ANSWER = """{"decision":"block","reason":"r"}"""
private const val JSON = "Content-Type: application/json"
private const val DONE = "done\n"
private const val TIMINGS = """{"planMicros":1}"""
private const val MULTIBYTE = "val greeting = \"héllo ✓\"\n"

/** What the listener on [socket] answers to [request], whose own framing ends it: the sending side stays open. */
private fun ask(socket: Path, request: String): String =
    SocketChannel.open(UnixDomainSocketAddress.of(socket)).use { channel ->
        channel.write(ByteBuffer.wrap(request.toByteArray()))
        Channels.newInputStream(channel).readAllBytes().toString(Charsets.UTF_8)
    }

/** A connection that speaks MCP to the listener on [socket] as Codex does: one JSON message a line for as long as it stays open. */
private class McpConnection(
    socket: Path
) : AutoCloseable {
    private val channel = SocketChannel.open(UnixDomainSocketAddress.of(socket))
    private val replies = Channels.newInputStream(channel).bufferedReader()

    fun tell(message: String) {
        channel.write(ByteBuffer.wrap("$message\n".toByteArray()))
    }

    fun call(message: String): JsonObject {
        tell(message)
        return parseObject(replies.readLine())!!
    }

    override fun close() {
        channel.close()
    }
}

@Timeout(60)
class FrontsTest {
    private val events = CopyOnWriteArrayList<HookEvent>()
    private val commands = CopyOnWriteArrayList<List<String>>()
    private val checks = CopyOnWriteArrayList<Pair<String, String>>()
    private val fronts =
        Fronts(
            hook = {
                events += it
                ANSWER
            },
            admin = {
                commands += it
                DONE
            },
            check = { path, content ->
                checks += path to content
                TIMINGS
            },
            onError = { _, failure -> throw failure },
        )
    private val directories = mutableListOf<Path>()
    private val port by lazy { fronts.listenHttp(0) }
    private val socket by lazy { socketPath().also(fronts::listenUnix) }

    /** A path short enough to be a Unix socket's address, which one under the test's temporary directory may not be. */
    private fun socketPath(): Path =
        Files.createTempDirectory(Path.of("/tmp"), "fronts").also { directories.add(it) }.resolve("s")

    @AfterEach
    fun remove() {
        directories.forEach { it.toFile().deleteRecursively() }
    }

    private fun handled(): List<String> =
        events.map { "${it.harness} ${it.name} ${it.session}" }

    /** What the listener answers to a POST of an event to [path] that carries [headers]. */
    private fun post(path: String, vararg headers: String): String =
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            val head = (listOf("POST $path HTTP/1.1", "Content-Length: ${EVENT.length}", "Connection: close") + headers).joinToString("\r\n")
            socket.getOutputStream().write("$head\r\n\r\n$EVENT".toByteArray())
            socket.getInputStream().readAllBytes().toString(Charsets.UTF_8)
        }

    @Test
    fun `the port is known once it is listened on, and not when it is taken`() {
        assertThat(fronts.httpPort).isNull()
        val listened = port
        assertThat(fronts.httpPort).isEqualTo(listened)
        val second = Fronts({ ANSWER }, { DONE }, { _, _ -> TIMINGS }) { _, failure -> throw failure }

        assertThrows<BindException> { second.listenHttp(port) }
        assertThat(second.httpPort).isNull()
    }

    @Test
    fun `an event a harness posts is handled and answered`() {
        val reply = post("/hook/claude", "Host: 127.0.0.1:$port", JSON)

        assertThat(reply).startsWith("HTTP/1.1 200")
        assertThat(reply).endsWith(ANSWER)
        assertThat(handled()).containsExactly("claude Stop s")
    }

    @Test
    fun `a request a web page could make is refused`() {
        val refused =
            listOf(
                post("/hook/claude", "Host: 127.0.0.1:$port", JSON, "Origin: https://example.com"),
                post("/hook/claude", "Host: 127.0.0.1:$port", "Content-Type: text/plain"),
                post("/hook/claude", "Host: example.com:$port", JSON),
            )

        refused.forEach { assertThat(it).startsWith("HTTP/1.1 403") }
        assertThat(events).isEmpty()
    }

    @Test
    fun `a path that names more than a harness is refused`() {
        assertThat(post("/hook/claude/0123abcd", "Host: 127.0.0.1:$port", JSON)).startsWith("HTTP/1.1 403")
        assertThat(events).isEmpty()
    }

    @Test
    fun `an event sent on the socket is handled for the harness its line names`() {
        assertThat(ask(socket, "HOOK codex\n$EVENT")).isEqualTo(ANSWER)
        assertThat(handled()).containsExactly("codex Stop s")
    }

    @Test
    fun `a command sent on the socket reaches the worker as its words`() {
        assertThat(ask(socket, "CMD mode  off\n")).isEqualTo(DONE)
        assertThat(commands).containsExactly(listOf("mode", "off"))
    }

    @Test
    fun `a command's words after a tab are separated by tabs, so that one may hold a space`() {
        ask(socket, "CMD check\t/a b/One.kt\t/c/Two.kt\n")

        assertThat(commands).containsExactly(listOf("check", "/a b/One.kt", "/c/Two.kt"))
    }

    @Test
    fun `content sent to be checked is read by its length in bytes, for a path that may hold a space`() {
        val reply = ask(socket, "CHECK ${MULTIBYTE.toByteArray().size} /a b/Greeting.kt\n$MULTIBYTE")

        assertThat(reply).isEqualTo(TIMINGS)
        assertThat(checks).containsExactly("/a b/Greeting.kt" to MULTIBYTE)
    }

    @Test
    fun `a hook that fails answers that it has nothing to say`() {
        val failures = CopyOnWriteArrayList<String>()
        val failing = Fronts(hook = { error("broken") }, admin = { "" }, check = { _, _ -> "" }, onError = { what, _ -> failures += what })

        assertThat(ask(socketPath().also(failing::listenUnix), "HOOK claude\n$EVENT")).isEqualTo("{}")
        assertThat(failures).containsExactly("hook")
    }

    @Test
    fun `a Codex connection is offered the one tool, and a call to it is handled as a hook event`() {
        McpConnection(socket).use { codex ->
            val initialized = codex.call("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05"}}""")
            codex.tell("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            val listed = codex.call("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
            val called = codex.call("""{"jsonrpc":"2.0","id":"three","method":"tools/call","params":{"name":"$MCP_TOOL","arguments":$EVENT}}""")

            assertThat(initialized.obj("result")?.str("protocolVersion")).isEqualTo("2024-11-05")
            assertThat(listed.int("id")).isEqualTo(2)
            assertThat(listed.obj("result")?.list("tools")?.map { (it as JsonObject).str("name") }).containsExactly(MCP_TOOL)
            assertThat(called.str("id")).isEqualTo("three")
            assertThat(called.obj("result")?.list("content")?.map { (it as JsonObject).str("text") }).containsExactly(ANSWER)
            assertThat(handled()).containsExactly("codex Stop s")
        }
    }

    @Test
    fun `a method the worker does not serve is answered with an error`() {
        McpConnection(socket).use { codex ->
            val reply = codex.call("""{"jsonrpc":"2.0","id":7,"method":"resources/list"}""")

            assertThat(reply.obj("error")?.int("code")).isEqualTo(-32601)
            assertThat(reply.keys).doesNotContain("result")
        }
    }

    @Test
    fun `a Codex connection is counted for as long as it is open`() {
        McpConnection(socket).use { codex ->
            codex.call("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")

            assertThat(fronts.mcpConnections.get()).isEqualTo(1)
        }

        await { fronts.mcpConnections.get() == 0 }
    }
}
