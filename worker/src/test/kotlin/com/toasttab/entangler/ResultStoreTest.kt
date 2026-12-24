package com.toasttab.entangler

import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.Outcome
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.ResultStore
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val DAY_MILLIS = 86_400_000L
private const val MEMORY_LIMIT = 20

private val FOUND = Analysis(Outcome.OK, listOf(Finding("detekt", "MagicNumber", "This expression contains a magic number.", 7, 12)), "one finding", 1_234, false, compiles = true)
private val CLEAN = Analysis(Outcome.OK, emptyList(), null, 50, false)

class ResultStoreTest {
    private val directory = Files.createTempDirectory("results")
    private val errors = CopyOnWriteArrayList<String>()

    @Test
    fun `a stored result reads back as a cached result with the same findings`() {
        ResultStore.open(directory, DAY_MILLIS, 10, System::currentTimeMillis).use { store ->
            store.write(listOf(sha256("a") to FOUND, sha256("b") to CLEAN), emptyList())

            val found = assertNotNull(store.read(sha256("a")))
            val clean = assertNotNull(store.read(sha256("b")))

            assertEquals(Outcome.OK, found.outcome)
            assertEquals(FOUND.findings, found.findings)
            assertEquals("one finding", found.note)
            assertEquals(1_234, found.micros)
            assertTrue(found.cached)
            assertEquals(true, found.compiles)
            assertTrue(clean.findings.isEmpty())
            assertNull(clean.note)
            assertNull(clean.compiles)
            assertNull(store.read(sha256("c")))
        }
    }

    @Test
    fun `rows unused for longer than the time to live are deleted`() {
        var now = 1_000L
        ResultStore.open(directory, 100, 10) { now }.use { store ->
            store.write(listOf(sha256("old") to CLEAN, sha256("read") to CLEAN), emptyList())
            now += 60
            store.write(listOf(sha256("new") to CLEAN), listOf(sha256("read")))
            now += 60

            store.purge()

            assertNull(store.read(sha256("old")))
            assertNotNull(store.read(sha256("read")))
            assertNotNull(store.read(sha256("new")))
        }
    }

    @Test
    fun `the least recently used rows beyond the limit are deleted`() {
        var now = 1_000L
        ResultStore.open(directory, DAY_MILLIS, 2) { now }.use { store ->
            listOf("a", "b", "c").forEach { name ->
                store.write(listOf(sha256(name) to CLEAN), emptyList())
                now++
            }
            store.write(emptyList(), listOf(sha256("a")))

            store.purge()

            assertNotNull(store.read(sha256("a")))
            assertNull(store.read(sha256("b")))
            assertNotNull(store.read(sha256("c")))
            assertEquals(2, store.rows())
        }
    }

    @Test
    fun `a file that is not a database is replaced by an empty store`() {
        directory.resolve("results.sqlite").writeText("not a database ".repeat(400))

        ResultStore.open(directory, DAY_MILLIS, 10, System::currentTimeMillis).use { store ->
            assertEquals(0, store.rows())
        }
    }

    @Test
    fun `a result finished in one cache is found by the next cache over the same directory`() {
        cache().use { it.finish(sha256("a"), FOUND) }

        cache().use { cache ->
            assertEquals(FOUND.findings, cache.stored(sha256("a"))?.findings)
            assertEquals(FOUND.findings, cache.known(sha256("a"))?.join()?.findings)
            assertNull(cache.stored(sha256("b")))
        }
        assertEquals(emptyList(), errors)
    }

    @Test
    fun `requests for a key share the computation that is under way`() {
        ResultCache(null, 10, ::record).use { cache ->
            val running = CompletableFuture<Analysis>()

            val first = cache.begin(sha256("a")) { running }
            val second = cache.begin(sha256("a")) { CompletableFuture() }

            assertSame(running, first)
            assertSame(running, second)
            assertSame(running, cache.known(sha256("a")))
        }
    }

    @Test
    fun `a finished result replaces its computation and reads as cached`() {
        ResultCache(null, 10, ::record).use { cache ->
            cache.begin(sha256("a")) { CompletableFuture() }

            cache.finish(sha256("a"), FOUND)

            val found = assertNotNull(cache.known(sha256("a"))).join()
            assertTrue(found.cached)
            assertEquals(FOUND.findings, found.findings)
        }
    }

    @Test
    fun `a failed result is not kept`() {
        ResultCache(null, 10, ::record).use { cache ->
            cache.begin(sha256("a")) { CompletableFuture() }

            cache.finish(sha256("a"), Analysis(Outcome.FAILED, emptyList(), "boom", 1, false))

            assertNull(cache.known(sha256("a")))
        }
    }

    @Test
    fun `memory keeps no more results than its limit`() {
        ResultCache(null, MEMORY_LIMIT, ::record).use { cache ->
            val keys = List(MEMORY_LIMIT * 10) { sha256("key $it") }
            keys.forEach { cache.finish(it, CLEAN) }

            val kept = keys.count { cache.known(it) != null }

            assertTrue(kept in 1..MEMORY_LIMIT, "kept $kept")
        }
    }

    private fun cache() =
        ResultCache(ResultStore.open(directory, DAY_MILLIS, 10, System::currentTimeMillis), 10, ::record)

    private fun record(where: String, failure: Throwable) {
        errors += "$where: $failure"
    }
}
