package com.toasttab.entangler.bench

import com.google.common.truth.Truth.assertThat
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI

class TransportsTest {
    @Test
    fun `a post sends the body as JSON on a connection of its own and reads the reply`() {
        val received = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/hook/claude") { exchange ->
            received += exchange.requestMethod
            received += exchange.requestHeaders.getFirst("Content-Type")
            received += exchange.requestHeaders.getFirst("Connection")
            received += exchange.requestBody.readAllBytes().decodeToString()
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }
        server.start()
        try {
            post(URI("http://127.0.0.1:${server.address.port}/hook/claude"), """{"hook_event_name":"Stop"}""")
        } finally {
            server.stop(0)
        }

        assertThat(received).containsExactly("POST", "application/json", "close", """{"hook_event_name":"Stop"}""").inOrder()
    }

    @Test
    fun `a served process answers each line with one line until it is closed`() {
        Served(listOf("cat")).use { served ->
            assertThat(served.exchange("one")).isEqualTo("one")
            assertThat(served.exchange("""{"id":2}""")).isEqualTo("""{"id":2}""")
        }
    }

    @Test
    fun `closing a served process that no longer reads does not fail`() {
        val served = Served(listOf("sh", "-c", "read line; exec 0<&-; echo ready"))
        assertThat(served.exchange("one")).isEqualTo("ready")
        assertThrows<IOException> { served.exchange("two") }

        served.close()
    }

    @Test
    fun `a served process that ends has no answer`() {
        Served(listOf("true")).use { served ->
            assertThrows<Exception> { served.exchange("one") }
        }
    }
}
