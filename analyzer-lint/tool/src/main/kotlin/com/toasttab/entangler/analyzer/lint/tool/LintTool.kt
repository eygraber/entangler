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

package com.toasttab.entangler.analyzer.lint.tool

import com.android.ide.common.resources.ResourceRepository
import com.android.tools.lint.LintCliFlags
import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import com.android.tools.lint.checks.DesugaredMethodLookup
import com.android.tools.lint.detector.api.AnsweredFolders
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.shared.EventThread
import com.toasttab.entangler.analyzer.shared.Place
import com.toasttab.entangler.analyzer.shared.Places
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.locks.ReentrantLock
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.withLock

/**
 * Runs lint's command-line entry point on one Kotlin file while keeping the compiler environment for its classpath alive between
 * requests. Calls for different environments may overlap. Calls for the same environment take turns.
 */
class LintTool :
    ToolHalf<LintSettings>,
    AutoCloseable {
    private val seats = Places(InstantSource.system(), Seat::dispose)

    init {
        AnsweredFolders.install()
        EventThread.retire()
    }

    override fun trim(idle: Duration): Int =
        seats.trim(idle)

    override fun release(environments: List<String>): Int =
        seats.release(environments)

    override fun count(): Int =
        seats.all().count { it.environment != null }

    override fun close() {
        seats.close()
        UastEnvironment.disposeApplicationEnvironment()
    }

    /**
     * Every issue of lint's report as a finding. One whose check gathered what it found across files is placed at no line, as
     * lint places what it tells of a project and not of a file. A run that left no report is one that could not work. A file
     * whose lint project names a directory for partial results is analyzed and then reported on, in two runs of lint.
     */
    override fun analyze(request: ToolRequest<LintSettings>): ToolReply {
        val settings = request.settings
        val seat = seats.enter(request.environment) { Seat(request.environment) }
        try {
            return seat.turn.withLock {
                val report = File(settings.report)
                val partial = settings.partial?.let(::File)
                partial?.deleteRecursively()
                partial?.mkdirs()
                val runs = mutableListOf<PooledMain>()
                var exit = 0
                for (pass in if (partial == null) listOf(Pass.WHOLE) else listOf(Pass.ANALYSIS, Pass.REPORT)) {
                    val main = main(seat, request, pass)
                    runs += main
                    exit = main.run((settings.args + pass.arguments).toTypedArray())
                    check(main.served) { "lint did not analyze the in-memory content" }
                    if (pass == Pass.ANALYSIS && exit != LintCliFlags.ERRNO_SUCCESS && exit != LintCliFlags.ERRNO_ERRORS) {
                        break
                    }
                }
                val reused = runs.first().reused
                if (!report.exists()) {
                    return@withLock ToolReply(ToolOutcome.UNABLE, "lint exit $exit without a report", emptyList(), emptyList(), null, reused)
                }
                val gathered = runs.flatMap { it.gathered }
                val findings = issues(report).map { if (it.rule in gathered) it.copy(line = 0, column = 0) else it }
                if (runs.any { it.readManifest } && settings.manifestUnsure != null) {
                    val note = "a check reads the merged manifest, and ${settings.manifestUnsure}"
                    return@withLock ToolReply(ToolOutcome.UNSURE, note, findings, emptyList(), null, reused)
                }
                ToolReply(ToolOutcome.TOLD, null, findings, emptyList(), null, reused)
            }
        } finally {
            seats.leave(seat, request.limit)
        }
    }

    private fun main(seat: Seat, request: ToolRequest<LintSettings>, pass: Pass): PooledMain {
        val settings = request.settings
        return PooledMain(
            seat,
            File(settings.empty),
            File(request.path),
            request.content,
            settings.beside.associate { Path.of(it.path) to it.content },
            settings.checkTestSources,
            settings.everyResource,
            settings.manifestUnsure == null,
            Surroundings(
                settings.sourceSet,
                settings.resources.map(::File),
                settings.resourcesStamp,
                settings.backported.map(::File),
                settings.folders.unitTests.map(::File),
                settings.folders.instrumentedTests.map(::File),
                settings.folders.testFixtures.map(::File),
            ),
            pass,
        )
    }

    /** The issues of the lint report at [report], each at its first location. The JDK's own parser reads it, and refuses a document type. */
    private fun issues(report: File): List<ToolFinding> {
        val factory = DocumentBuilderFactory.newDefaultInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val issues = factory.newDocumentBuilder().parse(report).documentElement.getElementsByTagName("issue")
        return (0 until issues.length).map { issues.item(it) as Element }.map { issue ->
            val location = issue.getElementsByTagName("location").item(0) as Element?
            ToolFinding(
                rule = issue.getAttribute("id"),
                message = issue.getAttribute("message"),
                file = location?.getAttribute("file").orEmpty(),
                line = location?.getAttribute("line")?.toIntOrNull() ?: 0,
                column = location?.getAttribute("column")?.toIntOrNull() ?: 0,
                severity = issue.getAttribute("severity"),
            )
        }
    }
}

/**
 * Which part of a lint run one run of lint's entry point is.
 *
 * @property arguments what tells lint's command line to do that part
 */
enum class Pass(
    val arguments: List<String>
) {
    /** Analysis and report at once, with the module's resources at hand throughout. */
    WHOLE(emptyList()),

    /** Analysis alone, which keeps what a check could not settle. */
    ANALYSIS(listOf("--analyze-only")),

    /** The report on what an analysis kept. */
    REPORT(listOf("--report-only")),
}

/** The place of one compiler environment, held by one run at a time. */
class Seat internal constructor(
    key: String
) : Place(key) {
    internal val turn = ReentrantLock(true)

    /** The environment an earlier run left here. Null until a run builds one, and again after a run that failed. */
    @Volatile
    var environment: UastEnvironment? = null

    /** The module's resources as a run last read them, and what names the files they were read from. */
    @Volatile
    internal var resources: Pair<String, ResourceRepository>? = null

    /** What the build desugars as a run last read it, and the files it was read from. */
    @Volatile
    internal var backported: Pair<List<File>, DesugaredMethodLookup>? = null

    /** Lets go of the environment, when a run left one. */
    fun dispose() {
        environment?.dispose()
        environment = null
        resources = null
        backported = null
    }
}

/**
 * What the build's lint task gives lint for a Kotlin file besides its classpath.
 *
 * @property sourceSet what kind of sources lint takes the file for, by the name lint has for the kind, or empty for no Kotlin file
 * @property resources the directories lint looks the module's resources up in
 * @property resourcesStamp names what [resources] hold
 * @property backported the files that list what the build desugars, when it desugars the core library
 * @property unitTests the unit-test source directories lint's project answers with
 * @property instrumentedTests the instrumented-test source directories lint's project answers with
 * @property testFixtures the test-fixture source directories lint's project answers with
 */
class Surroundings(
    val sourceSet: String,
    val resources: List<File>,
    val resourcesStamp: String,
    val backported: List<File>,
    val unitTests: List<File>,
    val instrumentedTests: List<File>,
    val testFixtures: List<File>,
)
