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

package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class RequirementsTest {
    @TempDir
    lateinit var home: Path

    private fun executable(name: String): Path {
        val file = home.resolve("bin").createDirectories().resolve(name)
        file.writeText("")
        file.toFile().setExecutable(true)
        return file
    }

    @Test
    fun `a machine with an SDK, Claude Code, entangler's hooks and llmposter lacks nothing`() {
        val sdk = home.resolve("sdk").createDirectories()
        val claude = executable("claude")
        val hook = """{"type": "command", "command": "/somewhere/bin/entangle hook claude SessionStart"}"""
        home.resolve(".claude").createDirectories().resolve("settings.json").writeText("""{"hooks": {"SessionStart": [{"hooks": [$hook]}]}}""")
        val environment = mapOf("ANDROID_HOME" to sdk.toString(), "PATH" to "/nowhere:${claude.parent}")

        assertThat(lacking(environment, home.toString(), executable("llmposter"))).isEmpty()
    }

    @Test
    fun `each thing a machine lacks is named with what to do about it`() {
        home.resolve(".claude").createDirectories().resolve("settings.json").writeText("""{"hooks": {}}""")

        val lacking = lacking(mapOf("PATH" to home.toString()), home.toString(), home.resolve("llmposter"))

        assertThat(lacking)
            .containsExactly(
                "no Android SDK at $home/Library/Android/sdk: set ANDROID_HOME to one",
                "no claude on the PATH: install Claude Code",
                "$home/.claude/settings.json has no entangler hooks: run bin/entangle install claude",
                "no llmposter executable for this machine at $home/llmposter",
            )
            .inOrder()
    }

    @Test
    fun `settings in the home the environment names count, and a machine llmposter is not released for lacks it`() {
        val hook = """{"type": "http", "url": "http://127.0.0.1:47912/hook/claude"}"""
        home.resolve("elsewhere").createDirectories().resolve("settings.json").writeText("""{"hooks": {"Stop": [{"hooks": [$hook]}]}}""")
        val environment = mapOf("CLAUDE_CONFIG_DIR" to "$home/elsewhere", "PATH" to executable("claude").parent.toString())

        assertThat(lackingScripted(environment, home.toString(), null)).containsExactly("no llmposter executable for this machine at null")
    }
}
