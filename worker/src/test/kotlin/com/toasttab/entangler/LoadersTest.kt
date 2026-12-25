package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Hosted
import com.toasttab.entangler.engine.Loaders
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

private const val THREADS = 8

class LoadersTest {
    private val directory = Files.createTempDirectory("loaders")
    private val loaders = Loaders(2)

    private fun used(name: String): Hosted =
        loaders.use(name, listOf(jar(name))) { it }

    @Test
    fun `one name gets one loader`() {
        assertThat(used("a")).isSameInstanceAs(used("a"))
    }

    @Test
    fun `the same jars under a new name get a new loader`() {
        val jars = listOf(jar("a"))

        assertThat(loaders.use("changed", jars) { it }).isNotSameInstanceAs(loaders.use("a", jars) { it })
    }

    @Test
    fun `the least recently used loader beyond the limit is replaced when it is asked for again`() {
        val a = used("a")
        val b = used("b")
        used("a")

        used("c")

        assertThat(used("a")).isSameInstanceAs(a)
        assertThat(used("b")).isNotSameInstanceAs(b)
    }

    @Test
    fun `a loader in use stays open, whatever else is asked for, until its use ends`() {
        val held = loaders.borrow("a", listOf(jar("a")))
        val b = used("b")
        used("c")

        assertThat(used("a")).isSameInstanceAs(held)
        assertThat(used("b")).isNotSameInstanceAs(b)

        loaders.release(held)
        used("c")
        used("d")

        assertThat(used("a")).isNotSameInstanceAs(held)
    }

    @Test
    fun `threads asking at once share the loader`() {
        val jars = listOf(jar("a"))
        val pool = Executors.newFixedThreadPool(THREADS)
        val together = CountDownLatch(1)

        val found =
            List(THREADS) {
                pool.submit<Any> {
                    together.await()
                    loaders.use("a", jars) { it }
                }
            }
        together.countDown()

        assertThat(found.map { it.get(10, TimeUnit.SECONDS) }.toSet().size).isEqualTo(1)
        pool.shutdown()
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
    }

    private fun jar(name: String): Path =
        directory.resolve("$name.jar").also { it.writeText(name) }
}
