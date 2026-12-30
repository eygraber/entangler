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

package com.toasttab.entangler.analyzer.api

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

private val NOTHING_REPORTED = Reported(emptyList(), emptyMap())

/** A stand-in for a [T] that callers pass along without calling its methods. */
private inline fun <reified T> unasked(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error("${method.name} was asked") } as T

/** A provider that implements only the required analyzer lookup and returns no analyzers. */
private object Bare : AnalyzerProvider {
    override fun analyzers(host: Host): List<Analyzer> =
        emptyList()
}

/** An analyzer that implements only the required id and plan and covers no files. */
private object Quiet : Analyzer {
    override val id = "quiet"

    override fun plan(target: Target): Plan =
        Plan.NotApplicable
}

class DefaultsTest {
    @Test
    fun `an analyzer that does not say otherwise costs nothing, rests on the source alone and stands in for its tasks whole`() {
        assertThat(Quiet.cost).isEqualTo(0)
        assertThat(Quiet.rank).isEqualTo(0)
        assertThat(Quiet.establishes).isEmpty()
        assertThat(Quiet.restsOn).containsExactly(Ground.SOURCE)
        assertThat(Quiet.standIn).isSameInstanceAs(StandIn.Whole)
        assertThat(Quiet.tooling).isSameInstanceAs(Tooling.None)
        assertThat(Quiet.release(listOf("kept"))).isEqualTo(0)
        assertThat(Quiet.kept()).isNull()
    }

    @Test
    fun `the source holds unless its analyzer failed, and that a file compiles holds only when its analyzer was whole`() {
        assertThat(Outcome.entries.filter(Ground.SOURCE::holds)).containsExactly(Outcome.OK, Outcome.SKIPPED, Outcome.DEGRADED).inOrder()
        assertThat(Outcome.entries.filter(Ground.COMPILES::holds)).containsExactly(Outcome.OK)
    }

    @Test
    fun `a provider that does not say otherwise reads no sections`() {
        assertThat(Bare.sections).isEmpty()
        assertThat(Bare.analyzers(unasked())).isEmpty()
    }

    @Test
    fun `an analyzer that stands in for its tasks whole leaves them nothing to read, and one a build resolves nothing for names nothing`() {
        assertThat(StandIn.Whole.unread(NOTHING_REPORTED)).isSameInstanceAs(Unread.NOTHING)
        assertThat(Tooling.None.artifacts(NOTHING_REPORTED)).isEmpty()
        assertThat(Tooling.None.versions(NOTHING_REPORTED)).isEmpty()
    }

    @Test
    fun `a tool's outcome prints as its name`() {
        assertThat(listOf(ToolOutcome.TOLD, ToolOutcome.UNSURE, ToolOutcome.UNABLE).map { it.toString() })
            .containsExactly("TOLD", "UNSURE", "UNABLE")
            .inOrder()
    }
}
