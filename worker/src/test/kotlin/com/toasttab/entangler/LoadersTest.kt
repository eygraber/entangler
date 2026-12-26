package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Hosted
import com.toasttab.entangler.engine.Loaders
import org.junit.jupiter.api.Test
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

private const val THREADS = 8

class LoadersTest {
    private val directory = Files.createTempDirectory("loaders")
    private val loaders = Loaders(Runnable::class.java, "no bridge is asked for")

    private fun used(name: String, jars: List<Path> = listOf(jar(name))): Hosted<Runnable> =
        loaders.borrow(name, jars).also(loaders::release)

    @Test
    fun `the same jars under a new name get a new loader`() {
        val jars = listOf(jar("a"))

        assertThat(used("changed", jars)).isNotSameInstanceAs(used("a", jars))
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
    fun `a loader's bridge is made by the first request that asks it, and no sooner`() {
        val lists = Loaders(MutableList::class.java, "java.util.ArrayList")
        val jars = listOf(jar("a"))
        lists.release(lists.borrow("a", jars))

        assertThat(lists.askCreated { it.size }).isEmpty()
        assertThat(lists.ask("a", jars) { it.size }).isEqualTo(0)
        assertThat(lists.askCreated { it.size }).containsExactly(0)
    }

    @Test
    fun `a loader beyond the limit is closed once its use has ended, with the bridge it made`() {
        val sockets = Loaders(Socket::class.java, "java.net.Socket")
        val first = sockets.ask("a", listOf(jar("a"))) { it }
        sockets.ask("b", listOf(jar("b"))) { it }
        val closedWithinLimit = first.isClosed

        sockets.ask("c", listOf(jar("c"))) { it }

        assertThat(closedWithinLimit).isFalse()
        assertThat(first.isClosed).isTrue()
    }

    @Test
    fun `a loader keeps the one bridge it made`() {
        val lists = Loaders(Collection::class.java, "java.util.ArrayList")
        val jars = listOf(jar("a"))

        assertThat(lists.ask("a", jars) { System.identityHashCode(it) }).isEqualTo(lists.ask("a", jars) { System.identityHashCode(it) })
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
                    used("a", jars)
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
