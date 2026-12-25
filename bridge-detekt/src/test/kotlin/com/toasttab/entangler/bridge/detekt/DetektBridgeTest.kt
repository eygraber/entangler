package com.toasttab.entangler.bridge.detekt

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.bridge.protocol.DetektRequest
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors

private val directory = Files.createTempDirectory("detekt-bridge")
private val jar = directory.resolve("lib.jar").also { write(it, directory.resolve("work"), "Api" to "public class Api {}") }

private fun file(index: Int, baseline: String? = null): DetektRequest =
    request("shared", directory, jar, "package app\n\nfun unknown(): Int = missing${index}x()\n", "src/main/kotlin/app/File$index.kt", baseline)

class DetektBridgeTest {
    @Test
    fun `source with a syntax error or a compiler error gets no rules run, and the reply says where the error is`() {
        val bridge = DetektBridge()
        try {
            val clean = bridge.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n}\n"))
            val markers = bridge.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n}\n<<<<<<< HEAD\n"))
            val unresolved = bridge.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n    missing()\n}\n"))

            assertThat(clean.errors).isEmpty()
            assertThat(clean.issues.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(markers.errors.map { it.line }).containsExactly(5)
            assertThat(markers.issues).isEmpty()
            assertThat(unresolved.errors.map { it.line }).containsExactly(4)
            assertThat(unresolved.issues).isEmpty()
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `requests at once for one setup with type resolution each get the answer for their own file`() {
        val bridge = DetektBridge()
        val threads = Executors.newFixedThreadPool(8)
        try {
            val replies = threads.invokeAll(List(48) { index -> Callable { bridge.analyze(file(index)) } }).map { it.get() }

            replies.forEachIndexed { index, reply ->
                assertThat(reply.errors.single().message).contains("missing${index}x")
            }
        } finally {
            threads.shutdown()
            bridge.close()
        }
    }

    @Test
    fun `a request that fails closes the setup, and the next one builds it again`() {
        val bridge = DetektBridge()
        try {
            bridge.analyze(file(0))
            val broken = Files.writeString(directory.resolve("baseline.xml"), "not a baseline")

            assertThat(runCatching { bridge.analyze(file(1, broken.toString())) }.isFailure).isTrue()
            assertThat(bridge.analyze(file(2)).reused).isFalse()
            assertThat(bridge.analyze(file(3)).reused).isTrue()
        } finally {
            bridge.close()
        }
    }
}
