package com.toasttab.entangler.engine

import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path

/** One problem reported by an analyzer, in the analyzer's own words. [line] and [column] are 1-based, or 0 when unknown. */
internal data class Finding(val analyzer: String, val rule: String, val message: String, val line: Int, val column: Int)

internal enum class Outcome {
    OK,
    SKIPPED,

    /** The analyzer ran but its input did not compile against the classpath it was given, so its findings are not trusted. */
    DEGRADED,
    FAILED,
}

/**
 * @property micros how long the analyzer ran, not counting time spent queued
 * @property cold whether the run had to build the compiler session it used
 * @property compiles whether the content compiled against the classpath. Null when the analyzer did not look.
 */
internal class Analysis(
    val outcome: Outcome,
    val findings: List<Finding>,
    val note: String?,
    val micros: Long,
    val cached: Boolean,
    val cold: Boolean = false,
    val compiles: Boolean? = null,
) {
    fun asCached(): Analysis =
        Analysis(outcome, findings, note, micros, true, compiles = compiles)
}

/** Another file the session has changed, which the file under analysis may refer to. */
internal class Source(val relPath: String, val content: String) {
    val hash: String = sha256(content)
}

/**
 * A file's content at one moment. Analyzers see [content], never the file on disk.
 *
 * @property context the session's other changed files that type-aware analyzers resolve [content] against, before the classpath
 * @property compileCheck whether an analyzer that resolves types must say if [content] compiles. Without it, it says so only when
 * it reports a finding.
 */
internal class Target(val worktree: Worktree, val relPath: String, val content: String, val context: List<Source> = emptyList(), val compileCheck: Boolean = false) {
    val hash: String = sha256(content)
    val fileName: String = relPath.substringAfterLast('/')
    val real: Path = worktree.root.resolve(relPath)

    /** Identifies [context]. Empty when there is none. */
    val contextHash: String = if (context.isEmpty()) "" else sha256(context.joinToString("|") { "${it.relPath}:${it.hash}" })
}

internal sealed interface Plan {
    /** The analyzer does not cover this file. */
    data object NotApplicable : Plan

    /** The analyzer covers this file but cannot run. [code] names the kind of reason, for counting. [reason] states it in full. */
    class Skip(val code: String, val reason: String) : Plan

    /**
     * @property fingerprint names everything besides the content that determines the result
     * @property lane what the run needs to itself, such as a kept compiler session, or null when it can run beside anything
     */
    class Run(val fingerprint: String, val lane: String?, val body: () -> Analysis) : Plan
}

/** One of the repository's own static analyzers, hosted in this process. */
internal interface Analyzer {
    val id: String

    fun plan(target: Target): Plan

    /** Closes compiler sessions unused for [idleMillis], then the least recently used ones beyond [keep]. */
    fun trim(idleMillis: Long, keep: Int) {
    }

    /** What the analyzer is keeping alive between requests, or null when it keeps nothing. */
    fun kept(): String? =
        null
}

/** What one analyzer run concluded. */
internal class Verdict(val outcome: Outcome, val findings: List<Finding>, val note: String? = null, val cold: Boolean = false, val compiles: Boolean? = null)

internal inline fun timed(block: () -> Verdict): Analysis {
    val start = System.nanoTime()
    val verdict = block()
    return Analysis(verdict.outcome, verdict.findings, verdict.note, (System.nanoTime() - start) / 1_000, false, verdict.cold, verdict.compiles)
}
