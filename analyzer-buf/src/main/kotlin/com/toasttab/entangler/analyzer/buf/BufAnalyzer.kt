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

package com.toasttab.entangler.analyzer.buf

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Printed
import com.toasttab.entangler.analyzer.api.SHOWN_LENGTH
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.formatting
import com.toasttab.entangler.analyzer.api.rewritten
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo

/**
 * buf as the build's buf plugin runs it: the build's own executable lints the workspace the plugin gives it, and checks how the
 * file is formatted when the build has it do that. buf reads the workspace as an archive on its input, so the content under
 * analysis is never written to disk.
 */
internal class BufAnalyzer(
    private val host: Host
) : Analyzer {
    /** A file of the workspace: [name] in the archive, read from [file]. */
    private class Entry(
        val name: String,
        val file: Path
    )

    /**
     * What a run needs besides the content.
     *
     * @property workspace the workspace file the build makes, or null when the workspace has its own or needs none
     * @property entries every file of the workspace but that one and the one under analysis
     * @property name the file under analysis, as the archive names it
     * @property arguments what the plugin passes buf besides the command and its input
     * @property unbuilt the directories of the workspace that a build makes and no worktree has
     */
    private class Setup(
        val exe: Path,
        val workspace: String?,
        val entries: List<Entry>,
        val name: String,
        val arguments: List<String>,
        val formats: Boolean,
        val unbuilt: List<String>,
        val fingerprint: String
    )

    override val id = BUF
    override val cost = COST
    override val rank = RANK
    override val standIn = BufStandIn
    override val tooling = BufTooling
    private val listings = host.fresh<Pair<Path, Boolean>, List<Path>>()

    override fun plan(target: Target): Plan {
        val setup = prepare(target) { return it }
        return Plan.Run(setup.fingerprint, null) { check(setup, target.content) }
    }

    /** [target] as buf would rewrite it, when the build has buf format its protobuf. */
    override fun format(target: Target): Formatting {
        val setup = prepare(target) { return it.formatting() }
        if (!setup.formats) {
            return Formatting.NotCovered
        }
        val ran = formatted(setup, target.content)
        return if (ran.exit == 0) {
            Formatting.Done(ran.output.toString(Charsets.UTF_8), emptyList())
        } else {
            Formatting.Unable("buf could not format the file: ${said(ran)}")
        }
    }

    private fun check(setup: Setup, content: String): Verdict {
        val ran = run(setup.exe, listOf("lint", ARCHIVE, "--path", setup.name, "--error-format=json") + setup.arguments, archive(setup, content))
        if (ran.exit != 0 && ran.exit != VIOLATIONS) {
            return Verdict(Outcome.FAILED, emptyList(), "buf lint could not run: ${said(ran)}")
        }
        val reported =
            ran.output
                .toString(Charsets.UTF_8)
                .lineSequence()
                .mapNotNull(::violation)
                .filter { it.path == setup.name }
                .map {
                    Finding(id, it.type, it.message, it.startLine, it.startColumn)
                }
                .toList()
        val uncompiled = reported.any { it.rule == COMPILE }
        if (uncompiled && setup.unbuilt.isNotEmpty()) {
            return Verdict(
                Outcome.DEGRADED,
                emptyList(),
                "no worktree has built ${setup.unbuilt.joinToString(
                    ", "
                )}, so what the file imports from there is missing: build the module once"
            )
        }
        if (!setup.formats || uncompiled) {
            return Verdict(Outcome.OK, reported)
        }
        val rewrite = formatted(setup, content)
        if (rewrite.exit != 0) {
            return Verdict(Outcome.FAILED, emptyList(), "buf format could not run: ${said(rewrite)}")
        }
        return Verdict(Outcome.OK, reported + listOfNotNull(rewritten(id, "buf", content, rewrite.output.toString(Charsets.UTF_8))))
    }

    /** buf's rewrite of [content] alone: how buf formats a file does not depend on the rest of its workspace. */
    private fun formatted(setup: Setup, content: String): Printed {
        val alone = setup.name.substringAfterLast('/')
        return run(setup.exe, listOf("format", ARCHIVE), zip(listOf(alone to content.toByteArray())))
    }

    /** What a run on [target] needs. Calls [otherwise] with the plan that says why when buf cannot run on it. */
    private inline fun prepare(target: Target, otherwise: (Plan) -> Nothing): Setup {
        val checkout = target.checkout
        val root = checkout.root
        val (buf, holder) = host.build.wiring(checkout).buf(target.relPath) ?: otherwise(Plan.NotApplicable)
        buf.unable?.let { otherwise(Plan.Skip("sync", "the last sync could not read how the build runs buf: $it")) }
        val exe =
            buf.exe?.let(Path::of)?.takeIf(host.files::exists)
                ?: otherwise(Plan.Skip("exe", "the buf that Gradle fetched is gone: run bin/entangle sync", sync = true))
        val config = buf.config?.let(root::resolve)
        val inside = target.relPath.removePrefix("$holder/")
        val workspace = buf.workspace
        if (workspace != null && config != null && !buf.config.startsWith('/') && host.files.identity(listOf(config)) != buf.configHash) {
            otherwise(
                Plan.Skip(
                    "config",
                    "${buf.config} changed since the build was synced, and the workspace the build makes holds it: run bin/entangle sync",
                    sync = true,
                )
            )
        }
        val unbuilt = mutableListOf<String>()
        val entries = mutableListOf<Entry>()
        val name: String
        val arguments: List<String>
        if (workspace != null) {
            for (module in buf.modules) {
                val place = place(checkout, module.dir)
                if (place == null) {
                    if (isBuilt(module.dir)) {
                        unbuilt += module.dir
                    }
                    continue
                }
                entries +=
                    files(place, tracked = false).map { Entry("${module.name}/${it.relativeTo(place).invariantSeparatorsPathString}", it) }
            }
            name = "${buf.modules.first { it.dir == holder }.name}/$inside"
            arguments = emptyList()
        } else {
            val place = root.resolve(holder)
            entries += files(place, tracked = true).map { Entry(it.relativeTo(place).invariantSeparatorsPathString, it) }
            name = inside
            arguments =
                if (buf.workspaceFile || config == null) {
                    emptyList()
                } else {
                    listOf(
                        "--config",
                        host.files.text(config)?.let(::withoutComments)
                            ?: otherwise(Plan.Skip("config", "${buf.config} is gone: run bin/entangle sync", sync = true))
                    )
                }
        }
        val others = entries.filter { it.name != name }
        val parts =
            listOf(
                host.files.stamp(exe),
                sha256(workspace.orEmpty()),
                sha256(arguments.joinToString("\n")),
                buf.formats.toString(),
                unbuilt.joinToString(","),
                sha256(others.joinToString("\n") { it.name }),
                host.files.identity(others.map { it.file }),
            )
        val fingerprint = parts.joinToString("#")
        return Setup(exe, workspace, others, name, arguments, buf.formats, unbuilt, fingerprint)
    }

    /** Where the directory at [relPath] is: in this worktree, or for one that a build makes, in the worktree that last built it. */
    private fun place(checkout: Checkout, relPath: String): Path? =
        (if (isBuilt(relPath)) host.build.built(checkout, relPath) else checkout.root.resolve(relPath))?.takeIf { it.isDirectory() }

    private fun isBuilt(relPath: String): Boolean =
        relPath.split('/').contains(BUILD)

    /**
     * The protobuf under [directory], and with [tracked] buf's settings too. [tracked] asks git, which leaves out what the
     * repository ignores and does not walk a whole checkout to find a few files.
     */
    private fun files(directory: Path, tracked: Boolean): List<Path> =
        listings.get(directory to tracked) { _ ->
            if (tracked) {
                val wanted = listOf("*.$PROTO") + BUF_SETTINGS.flatMap { listOf(it, "*/$it") }
                host.processes
                    .git(directory, listOf("ls-files", "--cached", "--others", "--exclude-standard", "--") + wanted)
                    .orEmpty()
                    .lineSequence()
                    .filter(String::isNotEmpty)
                    .map(directory::resolve)
                    .filter(Files::isRegularFile)
                    .sorted()
                    .toList()
            } else {
                Files.walk(directory).use { walk -> walk.filter { it.extension == PROTO && Files.isRegularFile(it) }.sorted().toList() }
            }
        }

    private fun archive(setup: Setup, content: String): ByteArray =
        zip(
            listOfNotNull(setup.workspace?.let { WORKSPACE to it.toByteArray() }) +
                setup.entries.map { it.name to it.file.readBytes() } +
                (setup.name to content.toByteArray())
        )

    private fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            for ((name, held) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(held)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    /** Runs buf with [input] on its input. Gradle fetches the executable as a plain file, so it is made runnable first, as the plugin does. */
    private fun run(exe: Path, arguments: List<String>, input: ByteArray): Printed {
        if (!Files.isExecutable(exe)) {
            exe.toFile().setExecutable(true)
        }
        return host.processes.run(listOf(exe.toString()) + arguments, host.scratch.temporary, input, LIMIT)
    }

    /** What the plugin hands buf as its configuration: the file without its comment lines. */
    private fun withoutComments(config: String): String =
        config.lineSequence().filterNot(COMMENT::matches).joinToString("\n")

    private fun said(ran: Printed): String =
        if (ran.exit == TIMED_OUT) {
            "buf did not finish in ${LIMIT.toSeconds()} s"
        } else {
            ran.errors.lineSequence().firstOrNull { it.isNotBlank() }?.take(SHOWN_LENGTH) ?: "exit ${ran.exit}"
        }
}

/** The id of the analyzer, which its findings are told under. */
internal const val BUF = "buf"
private const val COST = 20
private const val RANK = 60

/** The files buf reads its settings from, in a module or above the modules of a workspace. */
internal val BUF_SETTINGS = listOf("buf.yaml", "buf.work.yaml", "buf.lock")
private const val ARCHIVE = "-#format=zip"
private const val WORKSPACE = "buf.yaml"
private const val PROTO = "proto"
private const val BUILD = "build"
private const val COMPILE = "COMPILE"
private const val VIOLATIONS = 100
private val LIMIT = Duration.ofSeconds(60)
private val COMMENT = Regex("( ?)#.*")

/** buf as the nearest project that lints [relPath] with it runs it, and the directory it lints that holds the file. */
internal fun Synced.buf(relPath: String): Pair<BufWiring, String>? =
    nearest(relPath) { project -> project.buf?.let { buf -> buf.holder(relPath)?.let { buf to it } } }

/** A line of what `buf lint` prints as JSON: one violation. */
@Serializable
private class Violation @SkippedByGeneratedSerializer constructor() {
    val path: String? = null
    val type: String = ""
    val message: String = ""

    @SerialName("start_line")
    val startLine: Int = 0

    @SerialName("start_column")
    val startColumn: Int = 0
}

private fun violation(line: String): Violation? =
    try {
        VIOLATIONS_PRINTED.decodeFromString<Violation>(line)
    } catch (_: SerializationException) {
        null
    }

private val VIOLATIONS_PRINTED =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }
