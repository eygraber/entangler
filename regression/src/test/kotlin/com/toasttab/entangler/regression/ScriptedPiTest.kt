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
import com.toasttab.entangler.client.run
import com.toasttab.entangler.harness.pi.Pi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val ORIGIN = "http://127.0.0.1:4000"

class ScriptedPiTest {
    @TempDir
    lateinit var temporary: Path

    private fun executable(name: String, script: String): Path {
        val file = temporary.resolve("bin-$name").createDirectories().resolve(name)
        file.writeText(script)
        file.toFile().setExecutable(true)
        return file
    }

    @Test
    fun `a scripted pi home holds the extension this build installs, where pi looks for it, and the model's address`() {
        val home = temporary.resolve("home")
        home.resolve(".pi/agent/extensions").createDirectories().resolve("theirs.ts").writeText("export default function () {}\n")

        scriptedPiHome(home, Pi().setup, Path.of("/opt/entangler/bin/entangle"), ORIGIN)

        assertThat(home.resolve(".pi/agent/extensions/entangler.ts").readText()).isEqualTo(Pi().setup.content)
        assertThat(home.resolve(".pi/agent/extensions/theirs.ts").exists()).isFalse()
        assertThat(home.resolve(".pi/agent/models.json").readText())
            .isEqualTo(
                """{"providers":{"anthropic":{"baseUrl":"$ORIGIN","apiKey":"dummy","models":""" +
                    """[{"id":"scripted","cost":{"input":0,"output":0,"cacheRead":0,"cacheWrite":0}}]}}}"""
            )
    }

    @Test
    fun `the launcher the extension finds in a scripted pi home runs the installation's with what it was given`() {
        val home = temporary.resolve("home")
        val launcher = executable("entangle", "#!/bin/sh\necho \"$0: $*\"\n")

        scriptedPiHome(home, Pi().setup, launcher, ORIGIN)

        val ran = run(listOf(home.resolve(".entangler/bin/entangle").toString(), "hook", "pi"))
        assertThat(ran.output).isEqualTo("$launcher: hook pi\n")
    }

    @Test
    fun `a scripted pi session is signed in nowhere, keeps its files in its home and fetches nothing`() {
        val theirs =
            mapOf(
                "PATH" to "/usr/bin",
                "HOME" to "/home/dev",
                "ANTHROPIC_API_KEY" to "theirs",
                "ANTHROPIC_OAUTH_TOKEN" to "theirs",
                "ANTHROPIC_AUTH_TOKEN" to "theirs",
                "PI_CODING_AGENT_DIR" to "/elsewhere",
                "PI_CODING_AGENT_SESSION_DIR" to "/elsewhere/sessions",
            )

        assertThat(scriptedPiEnvironment(theirs, Path.of("/var/home")))
            .containsExactly("PATH", "/usr/bin", "HOME", "/var/home", "PI_OFFLINE", "1")
    }

    @Test
    fun `a scripted pi session's home is made before it is given its environment`() {
        val home = temporary.resolve("home")

        val environment = scriptedPiSession(home, Pi().setup, Path.of("/opt/entangler/bin/entangle"), ORIGIN, mapOf("PATH" to "/usr/bin"))

        assertThat(environment).containsExactly("PATH", "/usr/bin", "HOME", home.toString(), "PI_OFFLINE", "1")
        assertThat(home.resolve(".pi/agent/extensions/entangler.ts").exists()).isTrue()
    }

    @Test
    fun `a machine with a pi that runs and llmposter lacks nothing for a scripted pi session`() {
        val pi = executable("pi", "#!/bin/sh\n[ \"$1\" = --version ]\n")
        val llmposter = executable("llmposter", "")

        assertThat(lackingScriptedPi(mapOf("PATH" to "/nowhere:${pi.parent}"), llmposter)).isEmpty()
    }

    @Test
    fun `a machine without pi, with one that does not run, or without llmposter is told what it lacks`() {
        val broken = executable("pi", "#!/bin/sh\nexit 1\n")
        val unreadable = executable("pi-unreadable", "").resolveSibling("pi").also { it.writeText("#!/nowhere/node\n") }
        unreadable.toFile().setExecutable(true)
        val llmposter = executable("llmposter", "")

        assertThat(lackingScriptedPi(mapOf("PATH" to "/nowhere"), llmposter)).containsExactly("no pi on the PATH: install pi")
        assertThat(lackingScriptedPi(emptyMap(), llmposter)).containsExactly("no pi on the PATH: install pi")
        assertThat(lackingScriptedPi(mapOf("PATH" to broken.parent.toString()), llmposter))
            .containsExactly("$broken --version fails: pi needs a newer Node on the PATH")
        assertThat(lackingScriptedPi(mapOf("PATH" to unreadable.parent.toString()), llmposter))
            .containsExactly("$unreadable --version fails: pi needs a newer Node on the PATH")
        assertThat(lackingScriptedPi(mapOf("PATH" to broken.parent.toString()), null) { true })
            .containsExactly("no llmposter executable for this machine at null")
    }
}
