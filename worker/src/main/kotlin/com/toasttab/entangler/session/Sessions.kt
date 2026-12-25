package com.toasttab.entangler.session

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.workspace.TreeState
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.locks.ReentrantLock

/**
 * One version of a file and the analyses running or finished for it.
 *
 * @property wiring what the checkout's builds were known to wire when the analyses were started
 */
internal class Snapshot(
    val content: String,
    val hash: String,
    val wiring: Wiring,
    val analyses: Map<String, CompletableFuture<Analysis>>
)

/** What a session knows about one file it has changed. */
internal class FileState(
    val worktree: Worktree,
    val relPath: String
) {
    /** The file before the session first changed it. Null content means the file did not exist. */
    var baseline: Snapshot? = null
    var baselineKnown = false
    var current: Snapshot? = null
    var edited = false

    /** Analyses already folded into a reply, as `hash|analyzer`. */
    val folded = mutableSetOf<String>()

    /** Findings the agent has been told about, by signature. */
    val delivered = mutableSetOf<String>()
}

/**
 * What a look at a checkout found that the session has not been told about.
 *
 * @property tree null when git could not report on the checkout
 * @property changed the source files that differ from the checkout's commit or that a commit made here changed, each with the
 * content it had before, or null when it did not exist
 */
internal class Survey(
    val tree: TreeState?,
    val changed: Map<String, String?>
)

/** A checkout the session works in, which is not always the directory it was started in. */
internal class Checkout(
    val worktree: Worktree
) {
    /** The commit the checkout was at when the session last looked. */
    var commit: String? = null

    /** A look at the checkout that is under way or not folded into the session yet. */
    var survey: CompletableFuture<Survey>? = null
}

internal class Session {
    /** Held while one of the session's events is handled, so its events are handled one at a time. */
    val turn = ReentrantLock()
    val files = mutableMapOf<Path, FileState>()

    /** When the session last sent an event. */
    @Volatile
    var lastEvent: Instant = Instant.EPOCH

    /** Findings in the files a branch changes that the agent was told about when it asked Gradle to check them. */
    val reviewed = mutableSetOf<String>()

    /** The checkouts the session was started in, edited a file in or named in a shell command, by root. */
    val checkouts = mutableMapOf<Path, Checkout>()

    /** Whether the agent has been told which Gradle tasks the analyzers repeat. */
    var greeted = false
}

/** The sessions that sent an event within the idle limit. */
internal class Sessions(
    idleLimit: Duration
) {
    private val sessions = Caffeine.newBuilder().expireAfterAccess(idleLimit).executor(Runnable::run).build<String, Session>()

    val size: Int
        get() {
            sessions.cleanUp()
            return sessions.estimatedSize().toInt()
        }

    fun get(id: String): Session =
        sessions.get(id) { Session() }.also { it.lastEvent = Instant.now() }

    /** How many sessions sent an event within the last [span]. */
    fun active(span: Duration): Int {
        val since = Instant.now() - span
        return sessions.asMap().values.count { it.lastEvent >= since }
    }
}

/** Identifies a finding by what it says about which line of text, so it survives the line moving. */
internal fun signature(finding: Finding, lines: List<String>): String =
    "${finding.analyzer}|${finding.rule}|${finding.message}|${lines.getOrNull(finding.line - 1)?.trim().orEmpty()}"

/** One key per finding, numbering repeats of the same signature so each is tracked on its own. */
internal fun keys(findings: List<Finding>, lines: List<String>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return findings.map { finding ->
        val base = signature(finding, lines)
        "$base#${seen.merge(base, 1, Int::plus)}"
    }
}

/** The findings in [current] that [baseline] does not account for. */
internal fun introduced(current: List<Finding>, currentText: String, baseline: List<Finding>, baselineText: String?): List<Finding> {
    val accounted = mutableMapOf<String, Int>()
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
