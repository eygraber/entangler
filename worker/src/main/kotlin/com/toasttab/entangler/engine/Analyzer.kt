package com.toasttab.entangler.engine

import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.security.MessageDigest

/** One problem reported by an analyzer, in the analyzer's own words. [line] and [column] are 1-based, or 0 when unknown. */
internal data class Finding(val analyzer: String, val rule: String, val message: String, val line: Int, val column: Int)

internal enum class Outcome {
    OK,
    SKIPPED,

    /** The analyzer ran but its input did not compile against the classpath it was given, so its findings are not trusted. */
    DEGRADED,
    FAILED,
}

/** @property micros how long the analyzer ran, not counting time spent queued */
internal class Analysis(val outcome: Outcome, val findings: List<Finding>, val note: String?, val micros: Long, val cached: Boolean) {
    fun asCached(): Analysis =
        Analysis(outcome, findings, note, micros, true)
}

/** Another file the session has changed, which the file under analysis may refer to. */
internal class Source(val relPath: String, val content: String) {
    val hash: String = sha256(content)
}

/**
 * A file's content at one moment. Analyzers see [content], never the file on disk.
 *
 * @property context the session's other changed files that type-aware analyzers resolve [content] against, before the classpath
 */
internal class Target(val worktree: Worktree, val relPath: String, val content: String, val context: List<Source> = emptyList()) {
    val hash: String = sha256(content)
    val fileName: String = relPath.substringAfterLast('/')
    val real: Path = worktree.root.resolve(relPath)

    /** Identifies [context]. Empty when there is none. */
    val contextHash: String = if (context.isEmpty()) "" else sha256(context.joinToString("|") { "${it.relPath}:${it.hash}" })
}

internal sealed interface Plan {
    /** The analyzer does not cover this file. */
    data object NotApplicable : Plan

    /** The analyzer covers this file but cannot run, for the stated reason. */
    class Skip(val reason: String) : Plan

    /** [fingerprint] names everything besides the content that determines the result. */
    class Run(val fingerprint: String, val body: () -> Analysis) : Plan
}

/** One of the repository's own static analyzers, hosted in this process. Each one runs on its own thread, one request at a time. */
internal interface Analyzer {
    val id: String

    fun plan(target: Target): Plan
}

internal fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun stamp(vararg files: Path?): String =
    files.joinToString("|") { file ->
        val probe = file?.toFile()
        if (probe == null || !probe.exists()) "-" else "${probe.path}:${probe.lastModified()}:${probe.length()}"
    }

/** What one analyzer run concluded. */
internal class Verdict(val outcome: Outcome, val findings: List<Finding>, val note: String? = null)

internal inline fun timed(block: () -> Verdict): Analysis {
    val start = System.nanoTime()
    val verdict = block()
    return Analysis(verdict.outcome, verdict.findings, verdict.note, (System.nanoTime() - start) / 1_000, false)
}
