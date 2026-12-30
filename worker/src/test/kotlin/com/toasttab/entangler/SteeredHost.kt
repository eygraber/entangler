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

import com.toasttab.entangler.analyzer.api.Build
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.LintOptions
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Scratch
import com.toasttab.entangler.analyzer.api.SourceFacts
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.api.ToolHalves
import com.toasttab.entangler.analyzer.api.ToolPool
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

/**
 * Stands in for the tool halves of one tool, handling requests with a test-controlled [reply] and recording each request.
 *
 * @param kept how many environments the tool half says it has alive, each of which a release or a trim closes
 */
internal class ScriptedTools<S : Any>(
    private val kept: Int
) : ToolPool<S>,
    ToolHalf<S> {
    /** Handles a tool request. May throw to model a tool that failed to analyze the content. */
    var reply: (ToolRequest<S>) -> ToolReply = { told() }

    /** The requests the tool was given, in order. */
    val requests = mutableListOf<ToolRequest<S>>()

    /** The idle thresholds passed to the tool half's trim requests. */
    val trimmed = mutableListOf<Duration>()

    /** The environments requested for release, grouped by request. */
    val released = mutableListOf<List<String>>()

    private val users = mutableSetOf<String>()

    override fun <T> ask(user: String, name: String, classpath: List<Path>, call: (ToolHalf<S>) -> T): T {
        users += user
        return call(this)
    }

    override fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): List<T> =
        if (user in users) listOf(call(this)) else emptyList()

    override fun analyze(request: ToolRequest<S>): ToolReply {
        requests += request
        return reply(request)
    }

    override fun trim(idle: Duration): Int {
        trimmed += idle
        return kept
    }

    override fun release(environments: List<String>): Int {
        released += environments
        return kept
    }

    override fun count(): Int =
        kept
}

/** A completed tool response with [findings], using a new environment unless [reused]. */
internal fun told(findings: List<ToolFinding> = emptyList(), note: String? = null, reused: Boolean = false): ToolReply =
    ToolReply(ToolOutcome.TOLD, note, findings, emptyList(), null, reused)

/**
 * Delegates to [real] with test-controlled source classpaths and worktree build outputs. A test can change the classpath
 * during a run, as a build can.
 */
internal class SteeredBuild(
    private val real: Build
) : Build by real {
    /** The classpath for every module's sources, or null to use the real build. */
    var usual: ModuleClasspath? = null

    /** The source classpath for each other variant, keyed by variant name. */
    var variants: Map<String, ModuleClasspath> = emptyMap()

    /** The source classpaths for variants requested by the checkout's commands. */
    var asked: List<ModuleClasspath> = emptyList()

    /** The files git says differ, relative to the checkout. */
    var differing: List<String> = emptyList()

    /** The locations of built artifacts, keyed by their paths relative to the checkout. */
    var built: Map<String, Path> = emptyMap()

    override fun classpath(checkout: Checkout, module: String, sources: String): ModuleClasspath? =
        usual ?: real.classpath(checkout, module, sources)

    override fun classpath(checkout: Checkout, module: String, sources: String, variant: String): ModuleClasspath? =
        variants[variant]

    override fun reread(checkout: Checkout, module: String, sources: String) =
        real.reread(checkout, module, sources)

    override fun asked(checkout: Checkout, module: String, sources: String): List<ModuleClasspath> =
        asked

    override fun differing(checkout: Checkout): List<String> =
        differing

    override fun built(checkout: Checkout, relPath: String): Path? =
        built[relPath] ?: real.built(checkout, relPath)
}

/**
 * A host as [real] is, whose build is [build] and whose analyzers' tool halves are [pool], and which keeps what the analyzers
 * tell its scratch space to let go of.
 */
internal class SteeredHost(
    private val real: Host,
    override val build: SteeredBuild,
    pool: ScriptedTools<*>
) : Host by real {
    /** The keys of the kept trees an analyzer released, in order. */
    val released = mutableListOf<String>()

    /** How many times an analyzer had the kept trees trimmed. */
    var trims = 0

    override val tools =
        object : ToolHalves {
            override val directory = real.tools.directory

            @Suppress("UNCHECKED_CAST")
            override fun <S : Any> pool(settings: Class<S>): ToolPool<S> =
                pool as ToolPool<S>
        }

    override val scratch =
        object : Scratch by real.scratch {
            override fun release(key: String) {
                released += key
                real.scratch.release(key)
            }

            override fun trim() {
                trims++
                real.scratch.trim()
            }
        }
}

/**
 * What the main sources of [module] compile against as a lint model of the checkout at [root] would say it, with [entries] as
 * its classes and [stamp] naming the model as it is.
 */
internal fun compiledAgainst(root: Path, module: String, entries: List<Path>, stamp: String): ModuleClasspath =
    ModuleClasspath(
        module = module,
        test = false,
        android = false,
        boot = emptyList(),
        entries = entries,
        friends = emptyList(),
        compileTarget = "",
        manifest = null,
        lint =
        LintOptions(
            emptyList(),
            warningsAsErrors = false,
            checkTestSources = false,
            severities = emptyMap(),
            ignoreTestSources = false,
            ignoreTestFixtures = false,
        ),
        origin = root.resolve("$module/build/model"),
        stamp = stamp,
        sources = listOf(root.resolve("$module/src/main/kotlin")),
        compiled = 0,
        uses = emptyList(),
        modeled = true,
        checks = emptyList(),
        variant = "debug",
        library = false,
        facts = sourcesOfKind(SourceKind.MAIN),
        unbuilt = emptyList(),
        stale = emptyList(),
        generates = null,
        classes = ClassListing.of(entries, Instant.now()),
    )

/** What a lint model says of a source set of [kind] that has no resources, annotations or test folders. */
internal fun sourcesOfKind(kind: SourceKind): SourceFacts =
    SourceFacts(kind, emptyList(), emptyList(), null, emptyList(), TestFolders.NONE, emptyList())

/** The package `app.deep` of the class directory [classes] with two classes in it, as a build compiled them. */
internal fun compiledPackage(classes: Path): Path {
    val nested = classes.resolve("app/deep").createDirectories()
    nested.resolve("Kept.class").writeText("kept")
    nested.resolve("Gone.class").writeText("gone")
    return nested
}

/**
 * What a build that compiles a source set again does in a package of its class directory: deletes a class, writes one again
 * once it has deleted it, or adds one.
 */
internal val RECOMPILES: List<(Path) -> Unit> =
    listOf(
        { nested -> nested.resolve("Gone.class").deleteExisting() },
        { nested ->
            nested.resolve("Kept.class").deleteExisting()
            nested.resolve("Kept.class").writeText("kept, compiled again")
        },
        { nested -> nested.resolve("Added.class").writeText("added") },
    )
