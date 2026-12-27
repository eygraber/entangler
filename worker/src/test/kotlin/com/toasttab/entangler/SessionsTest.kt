package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.Outcome
import com.toasttab.entangler.engine.Verdict
import com.toasttab.entangler.session.Reading
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.session.Snapshot
import com.toasttab.entangler.session.introduced
import com.toasttab.entangler.session.keys
import com.toasttab.entangler.workspace.Wiring
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture

private const val BEFORE = "fun a() = 1\nfun b() = 2\n"
private val magic = Finding("detekt", "MagicNumber", "magic", 2, 11)

private val edited = Path.of("/repo/app/src/A.kt")
private val missing = Finding("kotlin", "NO_VALUE_FOR_PARAMETER", "No value passed for parameter 'b'.", 2, 1)
private val unwired = Wiring(emptyList(), emptyList(), { "" }, { emptyMap() }) { Instant.EPOCH }
private val soon = Duration.ofDays(1)

private fun uncompiled(formatter: Outcome) =
    Snapshot(
        BEFORE,
        unwired,
        mapOf(
            "detekt-tr" to finished(Outcome.DEGRADED, listOf(missing)),
            "spotless" to finished(formatter, emptyList())
        )
    )

private fun finished(outcome: Outcome, errors: List<Finding>) =
    CompletableFuture.completedFuture(Analysis(Verdict(outcome, emptyList(), errors = errors), Duration.ZERO, false))

class SessionsTest {
    @Test
    fun `a file stays with the session that edited it while that session sends events`() {
        val sessions = Sessions(Duration.ofHours(1), ::monotonic)
        val editor = sessions.get("editor")
        val other = sessions.get("other")

        sessions.edits(editor, edited)

        assertThat(sessions.editedByAnother(other, edited)).isTrue()
        assertThat(sessions.editedByAnother(editor, edited)).isFalse()
    }

    @Test
    fun `a file is free again once the session that edited it has gone quiet`() {
        val sessions = Sessions(Duration.ofHours(1), ::monotonic)
        val editor = sessions.get("editor")
        val other = sessions.get("other")
        sessions.edits(editor, edited)

        editor.lastEvent = Instant.now() - Duration.ofMinutes(6)

        assertThat(sessions.editedByAnother(other, edited)).isFalse()
    }

    @Test
    fun `a file is free again once the session that edited it has expired, though no session has asked about the file since`() {
        var now = Duration.ZERO
        val sessions = Sessions(Duration.ofHours(1)) { now }
        sessions.edits(sessions.get("editor"), edited)

        now += Duration.ofHours(2)

        assertThat(sessions.size).isEqualTo(0)
        assertThat(sessions.editedByAnother(sessions.get("other"), edited)).isFalse()
    }

    @Test
    fun `analyses agree only when they vouch for the same compiler errors`() {
        val one = uncompiled(Outcome.OK)
        val same = uncompiled(Outcome.OK)
        val elsewhere = finished(Outcome.DEGRADED, listOf(missing.copy(line = 3)))
        val other = Snapshot(BEFORE, unwired, mapOf("detekt-tr" to elsewhere, "spotless" to finished(Outcome.OK, emptyList())))

        assertThat(one.agrees(same)).isTrue()
        assertThat(one.agrees(other)).isFalse()
    }

    @Test
    fun `a finding that only moved is not introduced`() {
        val moved = magic.copy(line = 4)

        assertThat(introduced(listOf(moved), "\n\n$BEFORE", listOf(magic), BEFORE)).isEmpty()
    }

    @Test
    fun `a finding on a changed line is introduced`() {
        val after = "fun a() = 1\nfun b() = 3\n"

        assertThat(introduced(listOf(magic), after, listOf(magic), BEFORE)).containsExactly(magic)
    }

    @Test
    fun `a second copy of an existing finding is introduced once`() {
        val after = "${BEFORE}fun b() = 2\n"
        val copy = magic.copy(line = 3)

        assertThat(introduced(listOf(magic, copy), after, listOf(magic), BEFORE)).containsExactly(copy)
    }

    @Test
    fun `compiler errors in a new file are introduced when the formatter could work on it`() {
        val reading = uncompiled(Outcome.OK).introduced("detekt-tr", null, soon, true)

        assertThat((reading as Reading.Findings).list).containsExactly(missing)
    }

    @Test
    fun `compiler errors are not believed in content the formatter could not work on`() {
        val reading = uncompiled(Outcome.FAILED).introduced("detekt-tr", null, soon, true)

        assertThat(reading).isInstanceOf(Reading.Unreliable::class.java)
    }

    @Test
    fun `a new file has no baseline`() {
        assertThat(introduced(listOf(magic), BEFORE, emptyList(), null)).containsExactly(magic)
    }

    @Test
    fun `findings that differ only by message on one line get separate keys`() {
        val first = Finding("detekt", "UndocumentedPublicProperty", "The property A is missing documentation.", 1, 19)
        val second = first.copy(message = "The property B is missing documentation.", column = 22)

        assertThat(keys("detekt", listOf(first, second), listOf("enum class Mode { A, B }")).toSet().size).isEqualTo(2)
    }

    @Test
    fun `identical findings on identical lines get separate keys`() {
        val lines = listOf("val x = 5", "val x = 5")

        assertThat(keys("detekt", listOf(magic.copy(line = 1), magic.copy(line = 2)), lines).toSet().size).isEqualTo(2)
    }
}
