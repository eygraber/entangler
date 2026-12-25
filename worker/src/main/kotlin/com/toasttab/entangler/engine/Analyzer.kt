package com.toasttab.entangler.engine

import com.toasttab.entangler.monotonic
import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.time.Duration

/** One problem reported by an analyzer, in the analyzer's own words. [line] and [column] are 1-based, or 0 when unknown. */
internal data class Finding(
    val analyzer: String,
    val rule: String,
    val message: String,
    val line: Int,
    val column: Int
)

internal enum class Outcome {
    OK,
    SKIPPED,

    /** The analyzer ran but its input did not compile against the classpath it was given, so its findings are not trusted. */
    DEGRADED,
    FAILED,
}

/**
 * @property took how long the run took once it had a thread, which includes waiting its turn for a kept compiler session
 * @property cold whether the run had to build the compiler session it used
 */
internal class Analysis(
    val outcome: Outcome,
    val findings: List<Finding>,
    val note: String?,
    val took: Duration,
    val cached: Boolean,
    val cold: Boolean = false
) {
    fun asCached(): Analysis =
        Analysis(outcome, findings, note, took, true)
}

/** A file's content at one moment. Analyzers see [content], never the file on disk. */
internal class Target(
    val worktree: Worktree,
    val relPath: String,
    val content: String
) {
    val hash: String = sha256(content)
    val fileName: String = relPath.substringAfterLast('/')
    val real: Path = worktree.root.resolve(relPath)
}

internal sealed interface Plan {
    /** The analyzer does not cover this file. */
    data object NotApplicable : Plan

    /** The analyzer covers this file but cannot run. [code] names the kind of reason, for counting. [reason] states it in full. */
    class Skip(
        val code: String,
        val reason: String
    ) : Plan

    /**
     * @property fingerprint names everything besides the content that determines the result
     * @property session names the compiler session the run keeps alive for later runs, or null when it keeps none
     * @property purpose what [session] is for, the same for a session and the one that replaces it when its inputs change, or
     * null when the run keeps no session
     */
    class Run(
        val fingerprint: String,
        val session: String?,
        val purpose: String?,
        val body: () -> Analysis
    ) : Plan
}

/** One of the repository's own static analyzers, hosted in this process. */
internal interface Analyzer {
    val id: String

    fun plan(target: Target): Plan

    /** Closes compiler sessions unused for [idle], then the least recently used ones beyond [keep]. */
    fun trim(idle: Duration, keep: Int) {
    }

    /** What the analyzer is keeping alive between requests, or null when it keeps nothing. */
    fun kept(): String? =
        null
}

/** What one analyzer run concluded. */
internal class Verdict(
    val outcome: Outcome,
    val findings: List<Finding>,
    val note: String? = null,
    val cold: Boolean = false
)

internal inline fun timed(block: () -> Verdict): Analysis {
    val started = monotonic()
    val verdict = block()
    return Analysis(verdict.outcome, verdict.findings, verdict.note, monotonic() - started, false, verdict.cold)
}
