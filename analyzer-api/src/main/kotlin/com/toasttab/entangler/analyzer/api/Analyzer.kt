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

package com.toasttab.entangler.analyzer.api

import java.nio.file.Path
import java.time.Duration

/**
 * One problem reported by an analyzer, in the analyzer's own words. [line] and [column] are 1-based, or 0 when unknown.
 *
 * @property analyzer the id of the analyzer that reported it
 * @property rule the analyzer's name for the rule the problem breaks
 * @property message the analyzer’s description of the problem
 */
data class Finding(
    val analyzer: String,
    val rule: String,
    val message: String,
    val line: Int,
    val column: Int
)

/** How an analyzer run ended. */
enum class Outcome {
    /** The analyzer ran, and its findings are what it found. */
    OK,

    /** The analyzer covers the file but did not run, and the verdict's note says why. */
    SKIPPED,

    /** The analyzer ran but its input did not compile against the classpath it was given, so its findings are not trusted. */
    DEGRADED,

    /** The analyzer could not finish its run, and the verdict's note says why. */
    FAILED,
}

/** A fact about content that one analyzer's verdict establishes and other analyzers' findings depend on. */
enum class Ground {
    /** The content is source without conflict markers or an incomplete rewrite by a command. */
    SOURCE {
        override fun holds(outcome: Outcome): Boolean =
            outcome != Outcome.FAILED
    },

    /** The content compiles against its module's classes. */
    COMPILES {
        override fun holds(outcome: Outcome): Boolean =
            outcome == Outcome.OK
    };

    /** Whether a verdict with [outcome] from an analyzer that establishes this ground confirms it. */
    abstract fun holds(outcome: Outcome): Boolean
}

/** A git checkout with a Gradle build, which the worker reads and never writes. */
interface Checkout {
    /** The checkout's top directory. */
    val root: Path
}

/**
 * A file's content at one moment. Analyzers see [content], never the file on disk.
 *
 * @property checkout the checkout the file is in
 * @property relPath the file's path from the checkout's top directory
 */
class Target(
    val checkout: Checkout,
    val relPath: String,
    val content: String
) {
    /** The SHA-256 of [content] as UTF-8, in hexadecimal. */
    val hash: String

    /** How many bytes [content] is as UTF-8. */
    val bytes: Int

    init {
        val encoded = content.toByteArray()
        hash = sha256(encoded)
        bytes = encoded.size
    }
}

/** An analyzer’s plan for a target, determined before anything runs. */
sealed interface Plan {
    /** The analyzer does not cover this file. */
    data object NotApplicable : Plan

    /**
     * The analyzer covers this file but cannot run. [code] names the kind of reason, for counting. [reason] states it in full.
     *
     * @property tasks the Gradle tasks named in [reason] that build the analyzer’s missing inputs
     * @property sync whether the analyzer needs a build sync
     */
    class Skip(
        val code: String,
        val reason: String,
        val tasks: List<String> = emptyList(),
        val sync: Boolean = false,
    ) : Plan

    /**
     * A compiler session a run keeps alive for later runs.
     *
     * @property name what the worker knows the session by, which a session that replaces it does not share
     * @property purpose what the session is for, the same for a session and the one that replaces it when its inputs change
     * @property environments the names the analyzer keeps the run's compiler sessions under, which [Analyzer.release] takes
     */
    class Session(
        val name: String,
        val purpose: String,
        val environments: List<String>
    )

    /**
     * The analyzer covers this file and can run.
     *
     * @property fingerprint names everything besides the content that determines the result
     * @property session the compiler session the run keeps alive for later runs, or null when it keeps none
     * @property body runs the analyzer and returns what it concluded
     */
    class Run(
        val fingerprint: String,
        val session: Session?,
        val body: () -> Verdict
    ) : Plan
}

/** One of a repository's own static analyzers, hosted in the worker's process. */
interface Analyzer {
    /** The analyzer's name, which its findings and the event log carry. */
    val id: String

    /**
     * How long a run takes beside the other analyzers' runs. The worker starts the costliest first, and tries the cheapest
     * first when it formats a file.
     */
    val cost: Int
        get() = 0

    /** The facts about content that the analyzer’s verdict establishes. */
    val establishes: Set<Ground>
        get() = emptySet()

    /**
     * Facts about content that the analyzer cannot establish itself but needs to trust its findings. Every analyzer that
     * ran on the content and establishes one of these facts must confirm it.
     */
    val restsOn: Set<Ground>
        get() = setOf(Ground.SOURCE)

    /** The order in which the agent sees the analyzer’s tasks relative to other analyzers’ tasks, lowest first. */
    val rank: Int
        get() = cost

    /** How the analyzer stands in for the Gradle tasks that run it. */
    val standIn: StandIn
        get() = StandIn.Whole

    /** What a build resolved for the analyzer to run with. */
    val tooling: Tooling
        get() = Tooling.None

    /** Plans analysis of [target] without running anything. */
    fun plan(target: Target): Plan

    /** [target] as the analyzer would rewrite it, when it formats. */
    fun format(target: Target): Formatting =
        Formatting.NotCovered

    /** Closes what the analyzer keeps alive between requests and has not used for [idle]. */
    fun trim(idle: Duration) {
    }

    /** Closes the compiler sessions kept under the names [environments] that no run is using, and returns how many. */
    fun release(environments: Collection<String>): Int =
        0

    /** What the analyzer is keeping alive between requests, or null when it keeps nothing. */
    fun kept(): String? =
        null
}

/** What an analyzer module registers in `META-INF/services` for the worker to find. */
interface AnalyzerProvider {
    /** Parsers for the sections reported by the module’s sync readers. */
    val sections: List<SectionParser>
        get() = emptyList()

    /** The module's analyzers, which ask [host] for everything they need of the worker. */
    fun analyzers(host: Host): List<Analyzer>
}

/**
 * What one analyzer run concluded.
 *
 * @property outcome how the run ended
 * @property findings what the analyzer reported
 * @property note what went wrong in the run, or null when nothing did
 * @property cold whether the run had to start a compiler session, having none it kept to use
 * @property errors the compiler errors that stopped a type-resolving analyzer from running its rules, limited to those a build
 * would also report
 * @property unsettled whether what the run read besides the content was changing while it ran, as while a build rewrites a
 * module's classes, so that the same run may come out whole once that has ended
 * @property unbuilt the source sets whose classes are not built that declare names the compiler could not resolve
 * @property against what a run that did not resolve the file's types compiled it against, for the event log: where the
 * classpath was read from and how much of it there was, and nothing of any file's content
 * @property compiler every compiler error that stopped a type-resolving analyzer from running its rules, in the file's order,
 * for whoever asks to see them all: [errors] holds the ones among them a build would also report
 * @property doubt why [compiler] holds errors a build may not report, in a few words, or null when a build would report them all
 * @property tasks the Gradle tasks named in [note] that build the analyzer’s missing inputs
 * @property sync whether the analyzer needed a build sync
 */
class Verdict(
    val outcome: Outcome,
    val findings: List<Finding>,
    val note: String? = null,
    val cold: Boolean = false,
    val errors: List<Finding> = emptyList(),
    val unsettled: Boolean = false,
    val unbuilt: List<Unbuilt> = emptyList(),
    val against: String? = null,
    val compiler: List<Finding> = emptyList(),
    val doubt: String? = null,
    val tasks: List<String> = emptyList(),
    val sync: Boolean = false,
)

/** How much of what went wrong in a run is kept as its note. */
const val NOTE_LENGTH = 300

/** The analyzer name used to report compiler errors. */
const val COMPILER = "kotlin"
