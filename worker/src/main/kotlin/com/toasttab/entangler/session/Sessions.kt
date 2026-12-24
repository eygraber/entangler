package com.toasttab.entangler.session

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Ticker
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture

/** One version of a file and the analyses running or finished for it. */
internal class Snapshot(val content: String, val hash: String, val analyses: Map<String, CompletableFuture<Analysis>>)

/** What a session knows about one file it has changed. */
internal class FileState(val worktree: Worktree, val relPath: String) {
    /** The file before the session first changed it. Null content means the file did not exist. */
    var baseline: Snapshot? = null
    var baselineKnown = false
    var current: Snapshot? = null
    var edited = false

    /** Analyses already folded into a reply, as `hash|analyzer`. */
    val folded = HashSet<String>()

    /** Findings the agent has been told about, by signature. */
    val delivered = LinkedHashMap<String, Finding>()
}

internal class Session(val id: String, val harness: String) {
    val files = LinkedHashMap<Path, FileState>()
    var repoBaseline: CompletableFuture<Analysis?>? = null
    val repoDelivered = HashSet<String>()
}

/** The sessions that sent an event within the idle limit. */
internal class Sessions(idleLimitMillis: Long, ticker: Ticker) {
    private val sessions = Caffeine.newBuilder().expireAfterAccess(Duration.ofMillis(idleLimitMillis)).ticker(ticker).executor(Runnable::run).build<String, Session>()

    val size: Int
        get() {
            sessions.cleanUp()
            return sessions.estimatedSize().toInt()
        }

    fun get(id: String, harness: String): Session =
        sessions.get(id) { Session(id, harness) }
}

/** Identifies a finding by what it says about which line of text, so it survives the line moving. */
internal fun signature(finding: Finding, lines: List<String>): String =
    "${finding.analyzer}|${finding.rule}|${finding.message}|${lines.getOrNull(finding.line - 1)?.trim().orEmpty()}"

/** One key per finding, numbering repeats of the same signature so each is tracked on its own. */
internal fun keys(findings: List<Finding>, lines: List<String>): List<String> {
    val seen = HashMap<String, Int>()
    return findings.map { finding ->
        val base = signature(finding, lines)
        "$base#${seen.merge(base, 1, Int::plus)}"
    }
}

/** The findings in [current] that [baseline] does not account for. */
internal fun introduced(current: List<Finding>, currentText: String, baseline: List<Finding>, baselineText: String?): List<Finding> {
    val accounted = HashMap<String, Int>()
    val baselineLines = baselineText?.lines().orEmpty()
    for (finding in baseline) {
        accounted.merge(signature(finding, baselineLines), 1, Int::plus)
    }
    val lines = currentText.lines()
    return current.filter { finding ->
        val key = signature(finding, lines)
        val left = accounted[key] ?: 0
        if (left > 0) {
            accounted[key] = left - 1
        }
        left == 0
    }
}
