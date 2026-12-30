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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

private const val NEGATED = "negated conditional"
private val TIMER = Change("app.Timer", "expired", "(J)Z", "NegateConditionalsMutator", NEGATED)
private val CLOCK = Change("app.Clock", "now", "()J", "PrimitiveReturnsMutator", "replaced long return with 0 for app/Clock::now")
private val LATER = Change("app.Timer", "later", "()V", "VoidMethodCallMutator", "removed call to app/Clock::tick")

private fun survivor(change: Change, line: Int): Mutant =
    Mutant(change, change.type.substringAfterLast('.') + ".kt", line, false)

private fun caught(change: Change, line: Int): Mutant =
    Mutant(change, change.type.substringAfterLast('.') + ".kt", line, true)

private fun mutation(status: String, line: Int): String =
    "<mutation detected='true' status='$status' numberOfTestsRun='1'><sourceFile>Timer.kt</sourceFile>" +
        "<mutatedClass>app.Timer</mutatedClass><mutatedMethod>expired</mutatedMethod><methodDescription>(J)Z</methodDescription>" +
        "<lineNumber>$line</lineNumber><mutator>org.pitest.mutationtest.engine.gregor.mutators.NegateConditionalsMutator</mutator>" +
        "<indexes><index>5</index></indexes><blocks><block>1</block></blocks><killingTest/><description>$NEGATED</description></mutation>"

class SurvivorsTest {
    @TempDir
    lateinit var temporary: File

    @Test
    fun `a report's changes are read with where they are, and only one no test failed on or reached is not caught`() {
        val statuses = listOf("KILLED", "SURVIVED", "NO_COVERAGE", "TIMED_OUT", "MEMORY_ERROR", "RUN_ERROR")
        val changes = statuses.mapIndexed { index, status -> mutation(status, index + 10) }.joinToString("\n")
        val xml =
            File(temporary, "mutations.xml").also {
                it.writeText("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<mutations>\n$changes\n</mutations>\n")
            }

        val read = mutants(xml)

        assertThat(read.map { it.change }.distinct()).containsExactly(TIMER)
        assertThat(read.map { it.source }.distinct()).containsExactly("Timer.kt")
        assertThat(read.map { it.line }).containsExactly(10, 11, 12, 13, 14, 15).inOrder()
        assertThat(read.map { it.caught }).containsExactly(true, false, false, true, true, true).inOrder()
    }

    @Test
    fun `a list is written a line to an entry in the order of what is changed, and read back as it was`() {
        val entries = listOf(Listed(TIMER, 2, "unobservable: the timer is cancelled first"), Listed(CLOCK, 1, OPEN))

        val text = written(entries)

        assertThat(text).isEqualTo(
            "app.Clock\tnow\t()J\tPrimitiveReturnsMutator\treplaced long return with 0 for app/Clock::now\t1\topen\n" +
                "app.Timer\texpired\t(J)Z\tNegateConditionalsMutator\tnegated conditional\t2\tunobservable: the timer is cancelled first\n"
        )
        assertThat(listed(text)).containsExactlyElementsIn(entries)
        assertThat(listed("")).isEmpty()
    }

    @Test
    fun `a line with a reason that is no judgement, with none after its word, without a count or short of a field is refused`() {
        val line = "app.Timer\texpired\t(J)Z\tNegateConditionalsMutator\t$NEGATED"
        val refused = listOf("$line\t1\tlater", "$line\t1\tgenerated: ", "$line\tone\topen", "$line\topen", "$line\t1")

        refused.forEach { text ->
            assertThat(assertThrows<IllegalArgumentException> { listed(text) }).hasMessageThat().contains(text)
        }
        assertThat(listed("$line\t1\tgenerated: a null check\n$line\t1\tenvironment: a real build").map { it.count }).containsExactly(1, 1)
    }

    @Test
    fun `a survivor the list does not have is unlisted, one whose entry is open is open, and a judged or caught one is neither`() {
        val mutants = listOf(survivor(TIMER, 12), survivor(CLOCK, 30), survivor(LATER, 40), caught(LATER, 41))
        val list = listOf(Listed(CLOCK, 1, OPEN), Listed(LATER, 1, "generated: the compiler's own check"))

        val compared = compared(mutants, list)

        assertThat(compared.unlisted).containsExactly(survivor(TIMER, 12))
        assertThat(compared.open).containsExactly(survivor(CLOCK, 30))
    }

    @Test
    fun `more survivors of a change than its entry counts are all unlisted, and fewer are accounted for`() {
        val list = listOf(Listed(TIMER, 2, "environment: a real clock"))

        val more = compared(listOf(survivor(TIMER, 14), survivor(TIMER, 12), survivor(TIMER, 13)), list)
        val fewer = compared(listOf(survivor(TIMER, 12)), list)

        assertThat(more.unlisted.map { it.line }).containsExactly(12, 13, 14).inOrder()
        assertThat(fewer.unlisted).isEmpty()
        assertThat(fewer.open).isEmpty()
    }

    @Test
    fun `recording keeps the reason of a change that still survives with its count now, opens a new one, and drops one that is caught`() {
        val list =
            listOf(Listed(TIMER, 3, "unobservable: the timer is cancelled first"), Listed(LATER, 1, "generated: the compiler's own check"))
        val mutants = listOf(survivor(TIMER, 12), caught(TIMER, 13), caught(LATER, 40), survivor(CLOCK, 30), survivor(CLOCK, 31))

        val recorded = recorded(mutants, list, every = true)

        assertThat(recorded).containsExactly(Listed(CLOCK, 2, OPEN), Listed(TIMER, 1, "unobservable: the timer is cancelled first")).inOrder()
    }

    @Test
    fun `recording a run of some classes leaves the entries of the others, which a run of every class drops`() {
        val list = listOf(Listed(CLOCK, 1, "environment: a real clock"), Listed(TIMER, 1, OPEN))
        val mutants = listOf(caught(TIMER, 12))

        assertThat(recorded(mutants, list, every = false)).containsExactly(Listed(CLOCK, 1, "environment: a real clock"))
        assertThat(recorded(mutants, list, every = true)).isEmpty()
    }

    @Test
    fun `a survivor is printed with its file and line, its class and method, and what was changed`() {
        assertThat(survivor(TIMER, 12).printed()).isEqualTo("  Timer.kt:12 Timer.expired NegateConditionals: negated conditional")
    }
}
