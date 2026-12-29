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
import com.toasttab.entangler.harness.Setup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isExecutable
import kotlin.io.path.writeText

/** What OpenCode calls its shell tool. */
internal const val OPENCODE_SHELL = "shell"

/** The model a scripted OpenCode session asks for, which [scriptedOpenCodeSettings] gives the provider the script answers as. */
internal const val OPENCODE_MODEL = "scripted/scripted"

/**
 * Makes [home] the home directory of a person who has OpenCode with entangler's plugin alone, as [setup] installs it. Where
 * the plugin looks for the launcher is a command that runs [launcher]. OpenCode there asks [origin] for its model.
 */
internal fun scriptedOpenCodeHome(home: Path, setup: Setup, launcher: Path, origin: String) {
    deleteTree(home)
    val settings = home.resolve(setup.directory)
    val plugin = settings.resolve(setup.file)
    plugin.parent.createDirectories()
    plugin.writeText(setup.content.orEmpty())
    settings.resolve("opencode.json").writeText(scriptedOpenCodeSettings(origin))
    reach(home, launcher)
}

/**
 * Makes [home] a scripted OpenCode session's home as [scriptedOpenCodeHome] does, and returns the environment the session
 * runs in, made of [theirs] as [scriptedOpenCodeEnvironment] does.
 */
internal fun scriptedOpenCodeSession(
    home: Path,
    setup: Setup,
    launcher: Path,
    origin: String,
    theirs: Map<String, String>
): Map<String, String> {
    scriptedOpenCodeHome(home, setup, launcher, origin)
    return scriptedOpenCodeEnvironment(theirs, home)
}

/**
 * OpenCode's settings with one provider that speaks Anthropic's protocol to [origin] with a key that is no key, and its one
 * model, which the session runs on.
 */
internal fun scriptedOpenCodeSettings(origin: String): String {
    val provider =
        OpenCodeProvider(
            name = "scripted",
            sdk = "@ai-sdk/anthropic",
            settings = OpenCodeProviderSettings("$origin/v1", "dummy"),
            models = mapOf(OPENCODE_MODEL.substringAfter('/') to emptyMap()),
        )
    val settings = OpenCodeSettings(mapOf(OPENCODE_MODEL.substringBefore('/') to provider), OPENCODE_MODEL)
    return Json.encodeToString(OpenCodeSettings.serializer(), settings)
}

/** OpenCode's settings: the [providers] it has models of, by name, and the [model] a session runs on. */
@Serializable
private class OpenCodeSettings(
    val providers: Map<String, OpenCodeProvider>,
    val model: String
)

/** A provider OpenCode shows as [name] and asks through the package [sdk], given [settings], for its [models]. */
@Serializable
private class OpenCodeProvider(
    val name: String,
    @SerialName("package") val sdk: String,
    val settings: OpenCodeProviderSettings,
    val models: Map<String, Map<String, String>>,
)

/** Where a provider is asked, [baseURL], and the [apiKey] it is asked with. */
@Serializable
private class OpenCodeProviderSettings(
    val baseURL: String,
    val apiKey: String
)

/**
 * The environment a scripted OpenCode session runs in: [theirs] without what signs a session in elsewhere or puts
 * OpenCode's files elsewhere, with its home at [home], no model but the scripted one and nothing fetched when OpenCode starts.
 */
internal fun scriptedOpenCodeEnvironment(theirs: Map<String, String>, home: Path): Map<String, String> =
    theirs - OPENCODE_OWN + mapOf("HOME" to home.toString()) + OPENCODE_QUIET.associateWith { "1" }

/**
 * What the scripted OpenCode session needs beside an Android SDK that a machine with this [environment] lacks: an `opencode`
 * on the PATH and [llmposter]'s executable. OpenCode is not run to find out, since it makes its directories in the home of
 * whoever runs it.
 */
fun lackingScriptedOpenCode(environment: Map<String, String>, llmposter: Path?): List<String> =
    listOfNotNull(
        if (onPath(environment, OPENCODE) == null) "no $OPENCODE on the PATH: install OpenCode" else null,
        if (llmposter?.isExecutable() == true) null else "no llmposter executable for this machine at $llmposter"
    )

private const val OPENCODE = "opencode"
private val OPENCODE_OWN =
    setOf(
        "ANTHROPIC_API_KEY",
        "ANTHROPIC_AUTH_TOKEN",
        "ANTHROPIC_BASE_URL",
        "OPENCODE_API_KEY",
        "OPENCODE_CONFIG",
        "OPENCODE_CONFIG_CONTENT",
        "OPENCODE_CONFIG_DIR",
        "XDG_CACHE_HOME",
        "XDG_CONFIG_HOME",
        "XDG_DATA_HOME",
        "XDG_STATE_HOME",
    )
private val OPENCODE_QUIET = listOf("OPENCODE_DISABLE_AUTOUPDATE", "OPENCODE_DISABLE_FREE_MODELS", "OPENCODE_DISABLE_MODELS_FETCH")
