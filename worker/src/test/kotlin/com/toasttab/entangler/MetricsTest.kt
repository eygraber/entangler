package com.toasttab.entangler

import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private const val HOUR_MILLIS = 3_600_000L
private const val KEEP_DAYS = 2L

class MetricsTest {
    private val directory = Files.createTempDirectory("metrics")
    private val errors = CopyOnWriteArrayList<String>()
    private var now = 1_000 * HOUR_MILLIS

    @Test
    fun `flushed values are reported with their count and spread`() {
        metrics().use { metrics ->
            (1..100L).forEach { metrics.record("queue length|lint", it) }
            metrics.flush()

            val row = metrics.report(1).lines().single { it.startsWith("| queue length, lint ") }

            assertEquals(listOf("queue length, lint", "100", "51", "50", "90", "99", "100"), row.trim('|').split('|').map { it.trim() })
        }
        assertEquals(emptyList(), errors)
    }

    @Test
    fun `microseconds are shown in milliseconds`() {
        metrics().use { metrics ->
            metrics.record("analysis µs|lint", 36_000)
            metrics.flush()

            assertContains(metrics.report(1), "| analysis ms, lint | 1 | 36.0 |")
        }
    }

    @Test
    fun `a later worker adds to the hour an earlier one wrote`() {
        metrics().use { it.record("hooks", 5) }

        metrics().use { metrics ->
            metrics.record("hooks", 7)
            metrics.flush()

            assertContains(metrics.report(1), "| hooks | 2 | 6 |")
        }
    }

    @Test
    fun `a report covers only the hours asked for`() {
        metrics().use { metrics ->
            metrics.record("early", 1)
            metrics.flush()
            now += 3 * HOUR_MILLIS
            metrics.record("late", 1)
            metrics.flush()

            val recent = metrics.report(2)

            assertContains(recent, "| late |")
            assertFalse("| early |" in recent)
            assertContains(metrics.report(4), "| early |")
        }
    }

    @Test
    fun `hours older than the retention are deleted`() {
        metrics().use { metrics ->
            metrics.record("old", 1)
            metrics.flush()
            now += (KEEP_DAYS * 24 + 1) * HOUR_MILLIS
            metrics.record("new", 1)
            metrics.flush()

            assertFalse("| old |" in metrics.report(10_000))
        }
    }

    @Test
    fun `nothing recorded reads as no metrics`() {
        metrics().use { assertEquals("no metrics recorded yet\n", it.report(1)) }
    }

    private fun metrics() =
        Metrics(directory, KEEP_DAYS, { now }) { where, failure -> errors += "$where: $failure" }
}
