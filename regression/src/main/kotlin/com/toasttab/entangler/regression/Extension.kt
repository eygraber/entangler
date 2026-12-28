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

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Worker
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText

/** Drops the sample analyzer into the installation's extensions directory and checks that its worker hosts it. */
internal class Extension : CliktCommand(name = "extension") {
    override fun help(context: Context): String =
        """
        An analyzer the installation does not ship, loaded from its extensions directory.

        Copies the sample analyzer's jar into the installation's extensions directory, stops the worker so that the next
        command starts it with the jar, and holds when:

        - check on a file of the kind the sample covers prints the sample's finding;

        - status lists the jar.

        Removes the jar and stops the worker afterwards. Needs no Android SDK. No model is called.
        """.trimIndent()

    override fun run() {
        val installation = Installation.current()
        val worker = Worker(installation)
        val checks = Checks(::println)
        Extending(installation.home, sampleJar(), checks) { worker.launcher(*it.toTypedArray()) }.run()
        throw ProgramResult(checks.finish())
    }
}

/** The sample analyzer's jar, which the program's distribution holds in `extension` beside its `lib`. */
private fun sampleJar(): Path =
    Path.of(Extension::class.java.protectionDomain.codeSource.location.toURI()).parent.resolveSibling("extension")
        .listDirectoryEntries("*.jar").single()

/**
 * One run of the `extension` command in the installation at [home] with the analyzer in [jar]. [launch] runs the launcher with
 * the words it is given and returns what it printed.
 */
internal class Extending(
    home: Path,
    private val jar: Path,
    private val checks: Checks,
    private val launch: (List<String>) -> String
) {
    private val dropped = home.resolve("extensions").resolve(jar.name)
    private val scratch = home.resolve(SCRATCH)

    fun run() {
        try {
            dropped.parent.createDirectories()
            Files.copy(jar, dropped, StandardCopyOption.REPLACE_EXISTING)
            scratch.parent.createDirectories()
            scratch.writeText("anything\n")
            val _ = launch(listOf("stop"))
            val found = launch(listOf("check", scratch.toString()))
            checks.expect(FINDING in found, "check prints the finding of an analyzer loaded from the extensions directory", found)
            val status = launch(listOf("status"))
            checks.expect(status.lines().any { it.startsWith("extensions ") && jar.name in it }, "and status lists its jar", status)
        } finally {
            dropped.deleteIfExists()
            scratch.deleteIfExists()
            val _ = launch(listOf("stop"))
        }
    }
}

/** A file of the kind the sample analyzer covers, relative to the installation. */
private const val SCRATCH = "var/regression/extension/note.sample"

/** What `check` prints for the sample analyzer's one finding. */
private const val FINDING = "1:1 SampleRule: a sample finding"
