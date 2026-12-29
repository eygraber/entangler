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

import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.run
import com.toasttab.entangler.harness.Setup
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.isExecutable
import kotlin.io.path.writeText

/** What pi calls its shell tool. */
internal const val PI_SHELL = "bash"

/** The model a scripted pi session asks for, which [scriptedPiModels] gives the provider the script answers as. */
internal const val PI_MODEL = "anthropic/scripted"

/**
 * Makes [home] the home directory of a person who has pi with entangler's extension alone, as [setup] installs it. Where the
 * extension looks for the launcher, under `~/.entangler`, is a command that runs [launcher]: a link to the installation would
 * put the installation inside itself when the home is under it. pi there asks [origin] for its model.
 */
internal fun scriptedPiHome(home: Path, setup: Setup, launcher: Path, origin: String) {
    deleteTree(home)
    val agent = home.resolve(setup.directory)
    val extension = agent.resolve(setup.file)
    extension.parent.createDirectories()
    extension.writeText(setup.content.orEmpty())
    agent.resolve("models.json").writeText(scriptedPiModels(origin))
    reach(home, launcher)
}

/**
 * Makes [home] a scripted pi session's home as [scriptedPiHome] does, and returns the environment the session runs in, made
 * of [theirs] as [scriptedPiEnvironment] does.
 */
internal fun scriptedPiSession(home: Path, setup: Setup, launcher: Path, origin: String, theirs: Map<String, String>): Map<String, String> {
    scriptedPiHome(home, setup, launcher, origin)
    return scriptedPiEnvironment(theirs, home)
}

/** pi's `models.json` with one model of Anthropic's, which costs nothing and is asked for at [origin] with a key that is no key. */
internal fun scriptedPiModels(origin: String): String {
    val model = PiModel(PI_MODEL.substringAfter('/'), listOf("input", "output", "cacheRead", "cacheWrite").associateWith { 0 })
    val models = PiModels(mapOf(PI_MODEL.substringBefore('/') to PiProvider(origin, "dummy", listOf(model))))
    return Json.encodeToString(PiModels.serializer(), models)
}

/** pi's `models.json`: the [providers] it has models of, by name. */
@Serializable
private class PiModels(
    val providers: Map<String, PiProvider>
)

/** A provider pi asks at [baseUrl] with [apiKey] for its [models]. */
@Serializable
private class PiProvider(
    val baseUrl: String,
    val apiKey: String,
    val models: List<PiModel>,
)

/** A model pi knows by [id], with what each kind of token of it is charged in [cost]. */
@Serializable
private class PiModel(
    val id: String,
    val cost: Map<String, Int>
)

/**
 * The environment a scripted pi session runs in: [theirs] without what signs a session in elsewhere or puts pi's files
 * elsewhere, with its home at [home] and nothing fetched when pi starts.
 */
internal fun scriptedPiEnvironment(theirs: Map<String, String>, home: Path): Map<String, String> =
    theirs - PI_OWN + mapOf("HOME" to home.toString(), "PI_OFFLINE" to "1")

/**
 * What the scripted pi session needs beside an Android SDK that a machine with this [environment] lacks: a pi on the PATH
 * that [runs], which takes a Node new enough for it, and [llmposter]'s executable.
 */
fun lackingScriptedPi(environment: Map<String, String>, llmposter: Path?, runs: (Path) -> Boolean = ::runs): List<String> {
    val found = onPath(environment, PI)
    return listOfNotNull(
        when {
            found == null -> "no $PI on the PATH: install pi"
            !runs(found) -> "$found --version fails: pi needs a newer Node on the PATH"
            else -> null
        },
        if (llmposter?.isExecutable() == true) null else "no llmposter executable for this machine at $llmposter"
    )
}

private fun runs(pi: Path): Boolean =
    try {
        run(listOf(pi.toString(), "--version"), limit = ANSWERS).status == 0
    } catch (_: IOException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

private const val PI = "pi"
private val PI_OWN =
    setOf("ANTHROPIC_API_KEY", "ANTHROPIC_OAUTH_TOKEN", "ANTHROPIC_AUTH_TOKEN", "PI_CODING_AGENT_DIR", "PI_CODING_AGENT_SESSION_DIR")
private val ANSWERS = Duration.ofSeconds(30)
