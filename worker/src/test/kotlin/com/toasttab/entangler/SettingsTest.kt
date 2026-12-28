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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Duration
import kotlin.io.path.readText

class SettingsTest {
    private val home = homeAt(Files.createTempDirectory("settings").resolve("tool"))
    private val settings = Settings(home, emptyMap())

    @Test
    fun `the mode is on until one is set`() {
        assertThat(settings.mode()).isEqualTo(Mode.ON)
    }

    @Test
    fun `a mode set by its name in any case is the mode a later worker starts in`() {
        assertThat(settings.mode("Off")).isEqualTo(Mode.OFF)

        assertThat(settings.mode()).isEqualTo(Mode.OFF)
        assertThat(home.mode.readText()).isEqualTo("off\n")
        assertThat(Settings(home, emptyMap()).mode()).isEqualTo(Mode.OFF)
    }

    @Test
    fun `a name that is no mode leaves the mode as it was`() {
        settings.mode("off")

        assertThat(settings.mode("quiet")).isNull()
        assertThat(settings.mode()).isEqualTo(Mode.OFF)
    }

    @Test
    fun `an agent session rests after twenty idle minutes and eight hold compiler sessions, unless the environment says otherwise`() {
        val set = Settings(home, mapOf("ENTANGLER_AGENT_IDLE_MINUTES" to "1", "ENTANGLER_AGENT_SESSIONS" to "0"))

        assertThat(settings.agentIdle).isEqualTo(Duration.ofMinutes(20))
        assertThat(settings.agentLimit).isEqualTo(8)
        assertThat(set.agentIdle).isEqualTo(Duration.ofMinutes(1))
        assertThat(set.agentLimit).isEqualTo(1)
    }

    @Test
    fun `a limit is read from the environment`() {
        assertThat(Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "25")).editWait).isEqualTo(Duration.ofMillis(25))
        assertThat(settings.editWait).isEqualTo(Duration.ofMillis(400))
    }
}
