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

package com.toasttab.entangler.bench

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

private val BRIEF = Duration.ofMillis(5)
private val LONG = Duration.ofMinutes(10)

class TimeTest {
    @Test
    fun `a pause on this machine lasts at least as long as it is asked to, by this machine's clock`() {
        val began = SystemTime.nanos()

        SystemTime.pause(BRIEF)

        assertThat(SystemTime.millisSince(began)).isAtLeast(BRIEF.toMillis().toDouble())
    }

    @Test
    fun `a pause of no time, or of less, does not wait`() {
        val (took, _) =
            SystemTime.timed {
                SystemTime.pause(Duration.ZERO)
                SystemTime.pause(LONG.negated())
            }

        assertThat(took).isLessThan(LONG.toMillis().toDouble())
    }

    @Test
    fun `what a block takes is told with what it returned`() {
        val time = FakeTime()

        val (took, returned) =
            time.timed {
                time.pass(Duration.ofMillis(250))
                "done"
            }

        assertThat(took).isEqualTo(250.0)
        assertThat(returned).isEqualTo("done")
    }
}
