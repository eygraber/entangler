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

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.int
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.cli.Check
import com.toasttab.entangler.cli.Report
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.harness.antigravity.Antigravity
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.harness.codex.Codex
import com.toasttab.entangler.log.CheckTimings
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val SOURCE = "app/src/A.kt"
private const val BEFORE = "class A {\n    val old = name!!\n}\n"
private const val AFTER = "class A {\n    val old = name!!\n    val new = other!!\n}\n"
private const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle", "tasks": {"detekt": ["detekt"]}}"""
private const val APP_PROJECT = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "tasks": {"detekt": ["detekt"]}}"""
private const val BASELINED_PROJECT =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "tasks": {"detekt": ["detekt"]}, "sections": {"detekt": {"version": "2.0.0", "plugins": [],
        "tasks": [{"name": "detekt", "typed": false, "checked": true, "configs": [], "baseline": "config/baseline.xml"}]}}}"""
private const val EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$SOURCE","old_string":"a","new_string":"b"}"""
private const val LONGER = "class A {\n    val old = name!!\n    val new = other!!\n    val more = third!!\n}\n"
private const val PROPOSAL =
    ""","tool_name":"Edit","tool_input":{"file_path":"$SOURCE","old_string":"    val new = other!!\n","new_string":"    val new = other!!\n    val more = third!!\n"}"""
private const val OTHER = "app/src/B.kt"
private const val MARKED = "class B {\n    val b = name!!\n}\n"
private const val CLEAN = "class C\n"
private const val CALLER = "class B {\n    fun use() {\n        ignored()\n    }\n}\n"
private const val CALLER_EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$OTHER","old_string":"a","new_string":"b"}"""
private const val BROKEN = "class A {\n    val old = name!!\n    broken\n}\n"
private const val SHELL = ""","tool_name":"Bash","tool_input":{"command":"python3 rewrite.py"}"""
private const val SEARCH = ""","tool_name":"Grep","tool_input":{"pattern":"name"}"""
private const val LATER = "app/src/Later.kt"
private const val GRADLE = ""","tool_name":"Bash","tool_input":{"command":"./gradlew detekt"}"""
private const val SPACED = "app/src/Two Words.kt"
private val TWENTY = "class A {\n" + "    val a = name!!\n".repeat(20) + "}\n"
private val CLAUDE = ClaudeCode()
private val CODEX = Codex()
private val AGY = Antigravity()
private const val AGY_SHELL = ""","toolCall":{"name":"run_command","args":{"CommandLine":"python3 rewrite.py"}}"""
private val SYNC_LIMIT = Duration.ofMinutes(2)
private val IDLE = Duration.ofMinutes(20)
private const val IGNORING = "class A {\n    fun use() {\n        ignored()\n    }\n}\n"
private const val UNCOMPILED = "class A {\n    broken\n}\n"
private const val LACKING = "class A {\n    val fixture = Fixture()\n}\n"
private val FIXTURES = Unbuilt("lib", "debug test fixtures", emptyList(), ":lib:compileDebugTestFixturesKotlin", "")
private const val MISTYPED = "class A {\n    fun use() {\n        mistyped()\n    }\n}\n"
private const val TYPED_PROJECT =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": []}, "sections": {"lint": {"agp": "9.5.1"}}, "tasks": {"detektMain": ["detekt-tr"]}}"""
private const val TYPED_GRADLE = ""","tool_name":"Bash","tool_input":{"command":"./gradlew detektMain"}"""
private const val LINTED = """"compile": {"models": []}, "sections": {"lint": {"agp": "9.5.1"}}, "tasks": {"lint": ["lint"], """
private const val LINT_GRADLE = ""","tool_name":"Bash","tool_input":{"command":"./gradlew lint"}"""
private const val LAYOUT = "app/src/main/res/layout/screen.xml"
private const val OLD_LAYOUT = "app/src/main/res/layout/old.xml"
private const val IMAGE = "app/src/main/res/drawable-hdpi/icon.png"
private const val MARKED_LAYOUT = "<merge>\n    <!-- name!! -->\n</merge>\n"
private const val CLEAN_LAYOUT = "<merge/>\n"
private const val WIDE_LAYOUT = "app/src/main/res/layout-land/old.xml"

private fun lines(said: String): List<Int> =
    said.lines().filter { "detekt Marked" in it }.map { it.trim().substringBefore(':').toInt() }
private const val BY_A = ""","agent_id":"a""""
private const val BY_B = ""","agent_id":"b""""
private const val ENDING_AGAIN = ""","stop_hook_active":true"""
private const val SPACED_EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$SPACED","old_string":"a","new_string":"b"}"""

/**
 * Stands in for detekt once the checkout's builds are synced: reports every line that asserts a value is not null, and as
 * unformatted every line that ends in a space. Content with `broken` in it does not compile. While it is not [able], it covers
 * a file and cannot run. While it is not [strict], its rules allow assertions.
 */
private class Marked(
    private val wirings: Wirings
) : Analyzer {
    override val id = "detekt"

    @Volatile
    var able = true

    @Volatile
    var strict = true

    /** While set, a run finds what it reads changing under it. */
    @Volatile
    var rebuilding = false

    /** The compiler sessions requested for closure; it keeps one session named after itself. */
    val released = CopyOnWriteArrayList<String>()

    /** Each file scheduled for analysis, paired with the requesting thread. */
    val plans = CopyOnWriteArrayList<Pair<Path, Thread>>()

    /** An optional gate each run waits at before responding. */
    @Volatile
    var gate: CountDownLatch? = null

    /** Released once for each run that waits at the [gate]. */
    val waiting = Semaphore(0)

    override fun release(environments: Collection<String>): Int {
        released += environments
        return environments.size
    }

    override fun plan(target: Target): Plan {
        plans += target.checkout.root.resolve(target.relPath) to Thread.currentThread()
        return if (wirings.of(target.checkout as Worktree).models.isEmpty()) {
            Plan.NotApplicable
        } else if (!able) {
            Plan.Skip("classpath", "nothing is built yet")
        } else {
            val strict = strict
            Plan.Run("marked $strict", Plan.Session("marked", "marked", listOf("marked"))) {
                gate?.let {
                    waiting.release()
                    it.await()
                }
                if (rebuilding) {
                    return@Run Verdict(Outcome.FAILED, emptyList(), "a build was rewriting the classes", unsettled = true)
                }
                Verdict(
                    if ("broken" in target.content) Outcome.DEGRADED else Outcome.OK,
                    target.content.lines().mapIndexedNotNull { index, line ->
                        when {
                            "!!" in line && strict -> Finding("detekt", "Marked", "asserts a value is not null", index + 1, 1)
                            line.endsWith(" ") -> Finding("detekt", UNFORMATTED, "ends in a space", index + 1, 1)
                            else -> null
                        }
                    }
                )
            }
        }
    }
}

/** Stands in for lint: reports a layout for another configuration that has none in `layout` beside it. */
private class Defaults : Analyzer {
    override val id = "lint"

    override fun plan(target: Target): Plan {
        if ("/res/layout-" !in target.relPath) {
            return Plan.NotApplicable
        }
        val usual = target.checkout.root.resolve(target.relPath).let { it.parent.resolveSibling("layout").resolve(it.fileName) }
        return Plan.Run("defaults ${usual.exists()}", null) {
            Verdict(Outcome.OK, listOfNotNull(Finding("lint", "MissingDefaultResource", "has no default", 1, 1).takeIf { !usual.exists() }))
        }
    }
}

/**
 * Stands in for detekt with type resolution: reports every line that calls `ignored()`, which it could only tell by resolving
 * the call. Content that calls `mistyped()` does not compile, and it confirms the error on each such line. It covers no file
 * until it is [on]. While the file named [beside] holds `lenient`, it allows every call.
 */
private class Typed(
    private val wirings: Wirings
) : Analyzer {
    override val id = "detekt-tr"

    @Volatile
    var on = false

    @Volatile
    var beside: Path? = null

    override fun plan(target: Target): Plan =
        if (!on || wirings.of(target.checkout as Worktree).models.isEmpty()) {
            Plan.NotApplicable
        } else {
            val lenient = beside?.let { runCatching { it.readText() }.getOrNull() }.orEmpty().contains("lenient")
            Plan.Run("typed $lenient", null) {
                val errors =
                    target.content.lines().mapIndexedNotNull { index, line ->
                        if ("mistyped()" in line) Finding("kotlin", "NO_VALUE_FOR_PARAMETER", "No value passed", index + 1, 1) else null
                    }
                if ("Fixture()" in target.content) {
                    Verdict(Outcome.DEGRADED, emptyList(), "not built here", unbuilt = listOf(FIXTURES))
                } else if (errors.isNotEmpty()) {
                    Verdict(Outcome.DEGRADED, emptyList(), "${errors.size} compiler errors", errors = errors)
                } else {
                    Verdict(
                        Outcome.OK,
                        target.content.lines().mapIndexedNotNull { index, line ->
                            if ("ignored()" in line && !lenient) {
                                Finding("detekt-tr", "Ignored", "ignores what the call returns", index + 1, 1)
                            } else {
                                null
                            }
                        }
                    )
                }
            }
        }
}

class GuidanceTest {
    private val synced = SyncedRepository()
    private val home = synced.home
    private val go = synced.base.resolve("go")
    private val wirings = synced.wirings()
    private val settings = Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "120000"))
    private val stats = Stats(Journal(home.logs, "stats"), InstantSource.system()) { _, _ -> }
    private val marked = Marked(wirings)
    private val typed = Typed(wirings)
    private val scheduler =
        Scheduler(
            analyzers = listOf(marked, typed, Defaults()),
            cache = ResultCache(100),
            warmUpRuns = 0,
            stats = stats,
            history = SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            holders = Holders(8),
            now = ::monotonic,
            deadlines = Never,
            runLimit = Duration.ofMinutes(5),
            stalled = {},
            ended = {},
            onError = { _, _ -> },
        )
    private val events = Journal(home.logs, "events")

    /** How far ahead of the clock the sessions' idle time is measured by. */
    private var ahead = Duration.ZERO

    /** The clock used by guidance and sessions, or null to use the system clock. */
    private var time: Instant? = null
    private val clock = InstantSource { time ?: Instant.now() }
    private val sessions = Sessions(Duration.ofHours(1), IDLE, { monotonic() + ahead }, clock, Never, scheduler::released)
    private val guidance =
        Guidance(
            Worktrees(Unwatched),
            wirings,
            scheduler,
            builtIn,
            sessions,
            events,
            settings,
            stats,
            home.launcher,
            Duration.ofHours(1),
            clock,
        )

    init {
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN.replace("echo run", "while [ ! -e \"$go\" ]; do sleep 0.05; done; echo run"))
        synced.main.resolve(SOURCE).parent.createDirectories()
        synced.main.resolve(SOURCE).writeText(BEFORE)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "source")
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT, emptyMap())
    }

    @AfterEach
    fun release() {
        go.writeText("")
    }

    /** Sets the checkout's current commit as the point where its branch diverged from the default branch. */
    private fun branchFromHere() {
        synced.git("update-ref", "refs/remotes/origin/main", "HEAD")
        synced.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    }

    /** The output of [harness]'s hook for event [name] in the session, with [more] added to its payload. */
    private fun hook(
        name: String,
        more: String = "",
        harness: Harness = CLAUDE,
        session: String = "s",
        guidance: Guidance = this.guidance
    ): String {
        val event = harness.event(HookPayload.read("""{"hook_event_name":"$name","session_id":"$session","cwd":"${synced.main}"$more}""")!!)!!
        return harness.reply(event, guidance.handle(event))
    }

    /** Syncs a build whose `app` resolves types, then changes its build script and a source file, so the next event asks for a sync that waits. */
    private fun changeBuild() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()
        typed.on = true
        go.deleteExisting()
        synced.main.resolve("app/build.gradle").writeText("// app, with another dependency\n")
        synced.main.resolve(SOURCE).writeText(IGNORING)
    }

    /** Releases the waiting sync and waits for it to finish. */
    private fun letSync() {
        go.writeText("")
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        assertThat(wirings.of(synced.worktree).models).isNotEmpty()
    }

    private fun sync() {
        go.writeText("")
        wirings.sync(synced.worktree)
    }

    /** Waits for all analyses to finish, including those not yet planned. */
    private fun settle() {
        guidance.settle()
        scheduler.settle()
    }

    /** Waits for the scan triggered by the session's shell command and for analysis of the files it found. */
    private fun looked() {
        guidance.settle("s")
        settle()
    }

    /** What [reply] holds a turn or a subagent with, in either form a harness prints it, or null when it holds neither. */
    private fun holding(reply: String): String? =
        parseObject(reply)!!.let { it.str("reason") ?: it.obj("hookSpecificOutput")?.str("additionalContext") }

    /** The findings the session's turn is refused the end for, listed under their files as a reply lists findings. */
    private fun held(session: String = "s", harness: Harness = CLAUDE): String {
        assertThat(holding(hook("Stop", harness = harness, session = session))).isNotNull()
        return guidance.left(session).groupBy { it.relPath }.entries.joinToString("") { (path, told) ->
            "$path\n" + told.joinToString("") { it.finding.run { "  $line:$column $analyzer $rule: $message\n" } }
        }
    }

    /** The name used for a file in a hold. */
    private fun naming(file: String): String =
        "entangler: 1 file has static-analysis findings from this session. Run ${home.launcher} check $file and fix what it prints."

    private fun shell(command: String): String =
        ""","tool_name":"Bash","tool_input":{"command":"${command.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")}"}"""

    private fun said(reply: String): String =
        parseObject(reply)!!.obj("hookSpecificOutput")!!.str("additionalContext")!!

    @Test
    fun `while the sync a changed build script asked for is under way, what type resolution says waits, and the agent is told so once`() {
        changeBuild()

        val edited = said(hook("PostToolUse", EDIT))
        settle()
        val later = hook("PostToolUse", SEARCH)
        letSync()
        val first = hook("PostToolUse", SEARCH)
        settle()
        val synced = first + hook("PostToolUse", SEARCH)

        assertThat(edited).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(edited).contains("it cannot be said whether $SOURCE compiles for every variant the build has. That took ")
        assertThat(edited).endsWith("This waits for it and then prints it: ${home.launcher} check $SOURCE\n")
        assertThat(edited).doesNotContain("Ignored")
        assertThat(later).isEqualTo(NOTHING)
        assertThat(synced).contains("$SOURCE\\n  3:1 detekt-tr Ignored")
        assertThat(synced).doesNotContain("a build file changed")
    }

    @Test
    fun `a turn that ends while that sync is under way is held to wait for it, once`() {
        changeBuild()
        val hurried =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
            )
        hook("PostToolUse", EDIT)
        settle()

        val held = holding(hook("Stop", guidance = hurried))
        val again = hook("Stop", ENDING_AGAIN, guidance = hurried)

        assertThat(held).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(held).endsWith(
            "Before you finish, run this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        )
        assertThat(guidance.left("s")).isEmpty()
        assertThat(again).isEqualTo(NOTHING)
    }

    @Test
    fun `a later turn that ends while the same sync is under way does not wait for it again`() {
        changeBuild()
        val hurried =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
            )
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop", guidance = hurried)

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `a later turn that changed the file again while the same sync is under way does not wait for it again`() {
        changeBuild()
        val hurried =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
            )
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop", guidance = hurried)
        synced.main.resolve(SOURCE).writeText(IGNORING + "class Later\n")
        hook("PostToolUse", EDIT, guidance = hurried)

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `a turn that ends as that sync does is held by what the file is then found to hold`() {
        changeBuild()
        hook("PostToolUse", EDIT)
        go.writeText("")

        val stopped = holding(hook("Stop"))

        assertThat(stopped).isEqualTo(naming(SOURCE))
        assertThat(guidance.left("s").map { "${it.relPath} ${it.finding.line} ${it.finding.rule}" }).containsExactly("$SOURCE 3 Ignored")
    }

    @Test
    fun `a file changed before its checkout was synced is checked once it is, against what it held before`() {
        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(hook("PostToolUse", EDIT)).isEqualTo(NOTHING)
        assertThat(go.exists()).isFalse()
        letSync()
        val stopped = hook("Stop")
        val left = guidance.left("s")

        assertThat(stopped).isEqualTo("""{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"${naming(SOURCE)}"}}""")
        assertThat(left.map { "${it.relPath} ${it.finding.line} ${it.finding.rule}" }).containsExactly("$SOURCE 3 Marked")
    }

    @Test
    fun `a session that went idle gives up its compiler sessions, and when it returns it is told only what it was not told before`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)
        settle()
        val told = edited + hook("UserPromptSubmit")
        ahead += IDLE + Duration.ofMinutes(1)

        val rested = sessions.rest()
        val returned = hook("UserPromptSubmit")
        settle()
        val again = hook("UserPromptSubmit")
        synced.main.resolve(SOURCE).writeText(LONGER)
        val changed = hook("PostToolUse", EDIT)
        settle()
        val later = changed + hook("UserPromptSubmit")
        hook("Stop")

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(rested).isEqualTo(1)
        assertThat(marked.released).containsExactly("marked")
        assertThat(returned + again).doesNotContain("detekt Marked")
        assertThat(later).contains("4:1 detekt Marked")
        assertThat(later).doesNotContain("3:1 detekt Marked")
        assertThat(guidance.left("s").map { it.finding.line }).containsExactly(3, 4).inOrder()
    }

    @Test
    fun `a session that returns from idle is told nothing of a file whose committed content git cannot read by then`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()
        corrupt(synced.main, BEFORE)

        val returned = hook("UserPromptSubmit")
        settle()
        val stopped = hook("Stop")

        assertThat(returned + stopped).doesNotContain("detekt Marked")
        assertThat(stopped).isEqualTo(NOTHING)
    }

    @Test
    fun `a session that returns from idle is told nothing of a file that is gone by then`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()
        synced.main.resolve(SOURCE).deleteExisting()

        val returned = hook("UserPromptSubmit")
        settle()
        val stopped = hook("Stop")

        assertThat(returned + stopped).doesNotContain("detekt Marked")
        assertThat(stopped).isEqualTo(NOTHING)
    }

    @Test
    fun `a harness that refuses the end of a turn is given the same line as its reason`() {
        sync()
        hook("SessionStart", harness = CODEX)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL, CODEX)

        val stopped = parseObject(hook("Stop", harness = CODEX))!!

        assertThat(stopped.str("decision")).isEqualTo("block")
        assertThat(stopped.str("reason")).isEqualTo(naming(SOURCE))
    }

    @Test
    fun `an edit that is proposed and never made is not reported`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)

        val proposed = hook("PreToolUse", PROPOSAL)
        settle()
        val told = edited + proposed + hook("UserPromptSubmit")

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(told).doesNotContain("4:1 detekt Marked")
    }

    @Test
    fun `what a file already held is not told when the analyzer could not check it at first`() {
        sync()
        marked.able = false
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        marked.able = true
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", EDIT)
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).contains("4:1 detekt Marked")
        assertThat(reason).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `compiler errors that type resolution vouches for are told for a file whose earlier content compiled`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(MISTYPED)
        hook("PostToolUse", EDIT)

        assertThat(held()).contains("3:1 kotlin NO_VALUE_FOR_PARAMETER: No value passed")
    }

    @Test
    fun `a compiler error that was fixed counts as fixed, and is told again when it comes back`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(MISTYPED)
        hook("PostToolUse", EDIT)
        assertThat(held()).contains("3:1 kotlin NO_VALUE_FOR_PARAMETER")
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        assertThat(hook("Stop")).isEqualTo(NOTHING)

        synced.main.resolve(SOURCE).writeText(MISTYPED)

        assertThat(said(hook("PostToolUse", EDIT))).contains("3:1 kotlin NO_VALUE_FOR_PARAMETER")
        assertThat(Report.render(events.file)).contains("turn ends 2, blocked 1, findings fixed before the turn ended 1, still present 1")
    }

    @Test
    fun `a gradle task that resolves types is answered with the compiler errors that would fail it`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()
        typed.on = true
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(MISTYPED)

        val advised = said(hook("PreToolUse", TYPED_GRADLE))

        assertThat(advised).contains("the analyzers behind detektMain report these problems")
        assertThat(advised).contains("$SOURCE\n  3:1 kotlin NO_VALUE_FOR_PARAMETER")
    }

    @Test
    fun `compiler errors are not told for a file whose earlier content did not compile either`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText("class A {\n    fun use() {\n        mistyped()\n    }\n}\n")
        synced.git("commit", "--quiet", "-am", "does not compile")

        synced.main.resolve(SOURCE).writeText("class A {\n    fun use() {\n        mistyped()\n        mistyped()\n    }\n}\n")
        hook("PostToolUse", EDIT)

        val reason = holding(hook("Stop"))

        assertThat(reason).doesNotContain("NO_VALUE_FOR_PARAMETER")
        assertThat(reason).contains("could not be completed")
    }

    @Test
    fun `nothing is told about a file whose earlier content the analyzer cannot be believed about, and the report counts what was withheld`() {
        sync()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        synced.git("commit", "--quiet", "-am", "broken")

        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(Report.render(events.file)).contains("findings told to the agent: 0, withheld as unreliable: 2")
    }

    @Test
    fun `a look takes in so many changed files at a time, and the next takes in the rest`() {
        sync()
        hook("SessionStart")
        repeat(45) { synced.main.resolve("app/src/Many$it.kt").writeText(MARKED) }

        hook("PostToolUse", SHELL)
        hook("Stop")
        val stopped = holding(hook("Stop"))

        assertThat(guidance.left("s")).hasSize(45)
        assertThat(stopped).startsWith("entangler: 45 files have static-analysis findings from this session (app/src/Many")
        assertThat(stopped).endsWith(" and 40 more). Run ${home.launcher} check . and fix what it prints.")
    }

    @Test
    fun `files a shell command commits are taken in so many at a time too`() {
        sync()
        hook("SessionStart")
        repeat(45) { synced.main.resolve("app/src/Many$it.kt").writeText(MARKED) }
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "many")

        hook("PostToolUse", SHELL)
        hook("Stop")
        val stopped = holding(hook("Stop"))

        assertThat(guidance.left("s")).hasSize(45)
        assertThat(stopped).startsWith("entangler: 45 files have static-analysis findings from this session (app/src/Many")
        assertThat(stopped).endsWith(" and 40 more). Run ${home.launcher} check . and fix what it prints.")
    }

    @Test
    fun `a file edited through a link to its checkout is the file a shell command changes`() {
        sync()
        val linked = Files.createSymbolicLink(synced.base.resolve("link"), synced.main).resolve(SOURCE)
        val edit = ""","tool_name":"Edit","tool_input":{"file_path":"$linked","old_string":"a","new_string":"b"}"""
        hook("PreToolUse", edit)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", edit)
        synced.main.resolve(SOURCE).writeText(LONGER)

        hook("PostToolUse", SHELL)
        val reason = held()

        assertThat(lines(reason)).containsExactly(3, 4)
    }

    @Test
    fun `nothing is told about a file whose earlier content git cannot read`() {
        sync()
        corrupt(synced.main, BEFORE)
        synced.main.resolve(SOURCE).writeText(AFTER)

        hook("PostToolUse", EDIT)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `a file too large to read before an edit is compared with what its commit holds`() {
        sync()
        synced.main.resolve(SOURCE).writeText(BEFORE + "// filler\n".repeat(120_000))
        synced.git("commit", "--quiet", "-am", "large")

        hook("PreToolUse", EDIT)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `a file that differed before the session came to its checkout is not the session's`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("SessionStart")

        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `a file that differed when the session came to its checkout is the session's once it is modified after that time`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        time = Files.getLastModifiedTime(synced.main.resolve(OTHER)).toInstant() - Duration.ofMinutes(1)
        hook("SessionStart")

        hook("PostToolUse", SHELL)

        assertThat(held()).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    fun `an event is logged with the time of day it arrived`() {
        val arrived = Instant.parse("2026-01-01T00:00:00Z")
        time = arrived

        hook("SessionStart")

        assertThat(events.file.readLines().single()).contains("\"at\":${arrived.toEpochMilli()},")
    }

    @Test
    fun `a file a shell command changes is the session's, and is told once`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PostToolUse", SHELL)
        val reason = held()
        settle()

        assertThat(reason).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `a layout a shell command writes is the session's, and an image is not`() {
        sync()
        hook("SessionStart")
        listOf(LAYOUT, IMAGE).forEach { synced.main.resolve(it).parent.createDirectories() }
        synced.main.resolve(LAYOUT).writeText(MARKED_LAYOUT)
        synced.main.resolve(IMAGE).writeText(MARKED_LAYOUT)

        hook("PostToolUse", SHELL)
        val reason = held()

        assertThat(reason).contains("$LAYOUT\n  2:1 detekt Marked")
        assertThat(reason).doesNotContain(IMAGE)
    }

    @Test
    fun `nothing is told about a file once a shell command has put it back as it was`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(SOURCE).writeText(BEFORE)

        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `a file a shell command put back as it was is analyzed again as it is now by the look that finds it so`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        val told = hook("UserPromptSubmit")
        val planned = marked.plans.size
        synced.main.resolve(SOURCE).writeText(BEFORE)

        hook("PostToolUse", SHELL)
        looked()

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(marked.plans.drop(planned).map { it.first }).contains(synced.main.resolve(SOURCE))
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `a shell command that follows another at once waits for the look at what the first changed, and is told what it found`() {
        val patient =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "120000")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
            )
        sync()
        hook("SessionStart", guidance = patient)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL, guidance = patient)

        val told = hook("PreToolUse", SHELL, guidance = patient)

        assertThat(said(told)).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    @Timeout(60)
    fun `nothing is told about a file that is gone by the time its findings would be told`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val edited = hook("PostToolUse", EDIT)
        marked.waiting.acquire()
        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()
        settle()

        assertThat(edited).isEqualTo(NOTHING)
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `nothing is told about a file that no longer holds what was analyzed`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(SOURCE).writeText(BEFORE)

        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
    }

    @Test
    fun `what a file already held is not told when a shell command changes it`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)

        hook("PostToolUse", SHELL)
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `a file another session edited is not told to a session whose shell command ran meanwhile`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT, session = "other")

        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("3:1 detekt Marked")
    }

    @Test
    fun `a file another session's shell command changed is not told to a session whose command ran there afterwards`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL, session = "other")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL, session = "other")
        guidance.settle("other")

        hook("PreToolUse", SHELL)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    fun `a file a session's shell command changes is its own while another session works in the checkout, and not the other's`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PostToolUse", SHELL)
        val reason = held()
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")

        assertThat(reason).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("Stop", session = "other")).isEqualTo(NOTHING)
    }

    @Test
    fun `a file changed while no shell command ran is the session's that finds it first`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PreToolUse", SHELL)
        hook("PostToolUse", SHELL)
        val reason = held()
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")

        assertThat(reason).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("Stop", session = "other")).isEqualTo(NOTHING)
    }

    @Test
    fun `what Gradle says when it cannot configure the build a session changed is told once`() {
        sync()
        hook("SessionStart")
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve(SOURCE).writeText(AFTER)

        hook("PostToolUse", EDIT)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val told = hook("PostToolUse", SEARCH)

        assertThat(told).contains("Gradle cannot configure this build as the checkout is now")
        assertThat(told).contains("> Not allowed here")
        assertThat(hook("PostToolUse", SEARCH)).doesNotContain("Gradle cannot configure")
    }

    @Test
    fun `a file a shell command was seen to change goes to the session that edits it afterwards`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()

        hook("PostToolUse", EDIT, session = "other")

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("3:1 detekt Marked")
    }

    @Test
    fun `a typed finding a file held before is not told while the file is the session's only change`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")

        synced.main.resolve(OTHER).writeText("$CALLER\n")
        hook("PostToolUse", CALLER_EDIT)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `a typed finding is told in a second changed file though the file's earlier content shows it too`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")
        synced.main.resolve(SOURCE).writeText(CLEAN)
        hook("PostToolUse", EDIT)

        synced.main.resolve(OTHER).writeText("$CALLER\n")
        hook("PostToolUse", CALLER_EDIT)

        assertThat(held()).contains("$OTHER\n  3:1 detekt-tr Ignored")
    }

    @Test
    fun `a file is analyzed again once the session changes another file that its analysis reads`() {
        typed.on = true
        typed.beside = synced.main.resolve(OTHER)
        sync()
        synced.main.resolve(OTHER).writeText("// lenient\n")
        synced.main.resolve(SOURCE).writeText(CALLER)
        hook("PostToolUse", EDIT)
        settle()

        synced.main.resolve(OTHER).writeText(CLEAN)
        val edit = hook("PostToolUse", CALLER_EDIT)
        settle()

        assertThat(edit + hook("UserPromptSubmit")).contains("3:1 detekt-tr Ignored")
    }

    @Test
    fun `findings a reply has no room for go out with the next`() {
        sync()
        synced.main.resolve(SOURCE).writeText(TWENTY)
        val gate = CountDownLatch(1)
        marked.gate = gate
        hook("PostToolUse", EDIT)
        gate.countDown()
        settle()

        val first = said(hook("UserPromptSubmit"))
        val second = said(hook("UserPromptSubmit"))

        assertThat(lines(first)).containsExactlyElementsIn(2..16).inOrder()
        assertThat(first).contains("and 5 more\n")
        assertThat(lines(second)).containsExactlyElementsIn(17..21).inOrder()
        assertThat(second).doesNotContain("more")
    }

    @Test
    fun `a turn's end holds for every finding left, and counts as told those no reply had room for`() {
        sync()
        synced.main.resolve(SOURCE).writeText(TWENTY)
        hook("PostToolUse", EDIT)
        settle()
        hook("UserPromptSubmit")

        val reason = held()

        assertThat(lines(reason)).containsExactlyElementsIn(2..21).inOrder()
        assertThat(events.file.readLines().sumOf { parseObject(it)!!.list("told").size }).isEqualTo(20)
    }

    @Test
    fun `a file is checked again at a turn's end when the analyzer's rules have changed and the file has not`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        marked.strict = false

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `an analysis that went into a reply is not noted again at a turn's end that finds nothing changed`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        hook("UserPromptSubmit")

        hook("Stop")

        assertThat(parseObject(events.file.readLines().last())!!.list("analyses")).isEmpty()
    }

    @Test
    fun `a turn's end looks at a checkout again only after a tool call that could have changed a file unseen`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()
        assertThat(hook("PreToolUse", SHELL)).contains(OTHER)
        synced.main.resolve(LATER).writeText(MARKED)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)

        val afterAnEdit = held()
        hook("PostToolUse", SEARCH)
        val afterASearch = held()

        assertThat(afterAnEdit).contains(OTHER)
        assertThat(afterAnEdit).contains("3:1 detekt Marked")
        assertThat(afterAnEdit).doesNotContain(LATER)
        assertThat(afterASearch).contains(LATER)
    }

    @Test
    fun `a finding is kept for after a shell command in a harness whose agent reads nothing before a tool call`() {
        fun agy(event: String, more: String = ""): String {
            val read = AGY.event(HookPayload.read("""{"hookEventName":"$event","conversationId":"s","cwd":"${synced.main}"$more}""")!!)!!
            return AGY.reply(read, guidance.handle(read))
        }
        sync()
        agy("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        agy("PostToolUse", AGY_SHELL)
        looked()

        val before = agy("PreToolUse", AGY_SHELL)
        val after = agy("PostToolUse", """$AGY_SHELL,"result":"done"""")

        assertThat(before).isEqualTo("{}")
        assertThat(parseObject(after)!!.str("overwriteResult")).startsWith("done\n\n")
        assertThat(after).contains(OTHER)
    }

    @Test
    fun `a turn's end always looks again in a harness that tells of shell commands and patches only`() {
        sync()
        hook("SessionStart", harness = CODEX)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL, CODEX)
        looked()
        assertThat(hook("PreToolUse", SHELL, CODEX)).contains(OTHER)
        synced.main.resolve(LATER).writeText(MARKED)

        assertThat(held(harness = CODEX)).contains(LATER)
    }

    @Test
    fun `a look that git could not give is had again at the turn's end`() {
        sync()
        hook("SessionStart")
        val merging = synced.main.resolve(".git/MERGE_HEAD").also { it.writeText("") }
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        Files.delete(merging)

        assertThat(held()).contains(OTHER)
    }

    @Test
    fun `a turn's end is held once for a file an analyzer could not say anything about`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()

        val reason = holding(hook("Stop"))

        assertThat(reason).startsWith("entangler: static analysis could not be completed here for ")
        assertThat(reason).contains(SOURCE)
        assertThat(parseObject(events.file.readLines().last())!!.int("unanalyzed")).isEqualTo(1)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `an edit that uses classes no worktree has built is told so once, with the task that builds them, and does not hold the turn's end`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(LACKING)
        val edited = hook("PostToolUse", EDIT)
        settle()

        val told = edited + hook("UserPromptSubmit")

        assertThat(told).contains(SOURCE)
        assertThat(told).contains(
            " uses classes that no worktree of this repository has built: the debug test fixtures of lib. The analyzers that " +
                "resolve types cannot check it until those are built, and the unresolved references may not be errors in your " +
                "change. This Gradle task builds them: :lib:compileDebugTestFixturesKotlin. The file is checked again here once " +
                "they are built."
        )
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `a turn's end is held for a file whose classes a build was rewriting, and the file is analyzed again once it has ended`() {
        sync()
        marked.rebuilding = true
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        val during = holding(hook("Stop"))
        marked.rebuilding = false
        val after = holding(hook("Stop"))

        assertThat(during).startsWith("entangler: a build was rewriting the classes ")
        assertThat(during).contains("run ${home.launcher} check ")
        assertThat(during).contains(SOURCE)
        assertThat(during).doesNotContain("could not be completed")
        assertThat(after).isEqualTo(naming(SOURCE))
    }

    @Test
    fun `a turn's end is held again for such a file once it has changed and still cannot be analyzed`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop")
        synced.main.resolve(SOURCE).writeText("$UNCOMPILED\n")
        hook("PostToolUse", EDIT)
        settle()

        assertThat(holding(hook("Stop"))).contains("could not be completed")
    }

    @Test
    @Timeout(60)
    fun `a turn's end is not held for findings in a file that is deleted while the end waits for its analysis`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)
        settle()
        val told = edited + hook("UserPromptSubmit")
        synced.main.resolve(SOURCE).writeText("$AFTER\n")
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.waiting.acquire()

        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(ended.join()).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.int("unresolved")).isEqualTo(0)
    }

    @Test
    @Timeout(60)
    fun `a turn's end is not held for a file no analyzer could say anything about that is deleted while the end waits for its analysis`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.waiting.acquire()

        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()

        assertThat(ended.join()).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.int("unanalyzed")).isEqualTo(0)
    }

    @Test
    @Timeout(60)
    fun `a subagent's end is not held for a file that is deleted while the end waits for its analysis`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT + BY_A)
        settle()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("SubagentStop", BY_A) }
        marked.waiting.acquire()

        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()

        assertThat(ended.join()).isEqualTo(NOTHING)
    }

    @Test
    fun `a turn's end is not held for a file no analyzer could say anything about while git rewrites its checkout, and is once git has let go`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        val lock = synced.main.resolve(".git/index.lock")
        lock.writeText("")

        val during = hook("Stop")
        val recorded = parseObject(events.file.readLines().last())!!.int("unanalyzed")
        lock.deleteExisting()
        val after = holding(hook("Stop"))

        assertThat(during).isEqualTo(NOTHING)
        assertThat(recorded).isEqualTo(1)
        assertThat(after).startsWith("entangler: static analysis could not be completed here for ")
        assertThat(after).contains(SOURCE)
    }

    @Test
    fun `a file a turn's end left unsaid while git rewrote its checkout is read again at the first event after git has let go`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        val lock = synced.main.resolve(".git/index.lock")
        lock.writeText("")
        hook("Stop")
        settle()
        synced.main.resolve(SOURCE).writeText(AFTER)
        marked.plans.clear()

        hook("UserPromptSubmit")
        settle()
        val during = marked.plans.map { it.first }
        lock.deleteExisting()
        hook("UserPromptSubmit")
        settle()

        assertThat(during).isEmpty()
        assertThat(marked.plans.map { it.first }).contains(synced.main.resolve(SOURCE))
        assertThat(hook("UserPromptSubmit")).contains("3:1 detekt Marked")
    }

    @Test
    fun `a turn's end is held for a file no analyzer could say anything about when git still holds its checkout at the next end`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        synced.main.resolve(".git/index.lock").writeText("")
        hook("Stop")

        assertThat(holding(hook("Stop"))).contains("could not be completed")
    }

    @Test
    fun `a turn that ends on its second try says nothing, and what was not told is told at the next prompt`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)

        assertThat(hook("Stop", ENDING_AGAIN)).isEqualTo(NOTHING)
        settle()

        assertThat(edited + hook("UserPromptSubmit")).contains("3:1 detekt Marked")
    }

    @Test
    fun `a finding that was fixed and comes back is told again`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        hook("Stop")
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        assertThat(hook("Stop")).isEqualTo(NOTHING)

        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(said(hook("PostToolUse", EDIT))).contains("3:1 detekt Marked")
    }

    @Test
    fun `gradle tasks that repeat the analyzers are answered with what the branch introduces`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)

        val advised = said(hook("PreToolUse", GRADLE))

        assertThat(advised).contains("the analyzers behind detekt report these problems in the source files this branch changes")
        assertThat(advised).contains("$SOURCE\n  3:1 detekt Marked")
        assertThat(advised).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `findings an answer about gradle tasks has no room for go out with the next`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(TWENTY)

        val first = said(hook("PreToolUse", GRADLE))
        val second = said(hook("PreToolUse", GRADLE))

        assertThat(lines(first)).containsExactlyElementsIn(2..16).inOrder()
        assertThat(first).contains("and 5 more\n")
        assertThat(lines(second)).containsExactlyElementsIn(17..21).inOrder()
    }

    @Test
    fun `gradle tasks that repeat the analyzers are said to be unneeded when the analyzers find nothing`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)

        val advised = said(hook("PreToolUse", GRADLE))

        assertThat(advised).contains("detekt in that command repeats analyzers that found no problems in the 1 source file this branch changes")
    }

    @Test
    fun `gradle tasks behind a variable, in a loop, in a script or sent to the background are said to be unneeded as plain ones are`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)
        val scratch = synced.base.resolve("scratch").createDirectories()
        val gate = "G=\"./gradlew --offline\"\nP=:app\n\$G \$P:detekt --continue\n"
        synced.main.resolve("build").createDirectories().resolve("final.sh").writeText(gate)
        synced.main.resolve("x.sh").writeText("#!/bin/sh\n./gradlew detekt\n")
        scratch.resolve("final.sh").writeText("cd ${synced.main}/app\n../gradlew detekt\n")
        val commands =
            listOf(
                "G=\"./gradlew --offline\"; \$G :app:detekt",
                "P=:app; ./gradlew \$P:detekt",
                "G=./gradlew; P=:app; for t in detekt; do \$G \$P:\$t; done",
                "cat > final.sh <<'EOF'\n${gate}EOF\nbash final.sh",
                "./gradlew :app:detekt --continue > gate.log 2>&1 &",
                "bash build/final.sh",
                "sh ./x.sh 2>&1 | tail -40",
                "./x.sh",
                "bash $scratch/final.sh > $scratch/gate.log 2>&1",
            )

        val advised = commands.map { said(hook("PreToolUse", shell(it))) }

        advised.forEach { assertThat(it).contains("detekt in that command repeats analyzers that found no problems in the 1 source file") }
    }

    @Test
    fun `nothing is said about a command that only looks as if it asked gradle for the tasks, or runs a script that is not read`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)
        val scratch = synced.base.resolve("scratch").createDirectories()
        synced.main.resolve("long.sh").writeText("./gradlew detekt\n" + "# filler\n".repeat(8_000))
        synced.main.resolve("moving.sh").writeText("cd \"\$(dirname \"\$0\")\"\n./gradlew detekt\n")
        scratch.resolve("away.sh").writeText("cd $scratch\n./gradlew detekt\n")
        scratch.resolve("gate").createDirectories()
        val commands =
            listOf(
                "G=git; \$G detekt",
                "\$G :app:detekt",
                "./gradlew test -x detekt -x :detekt-rules:test",
                "git commit -m \"run ./gradlew detekt before pushing\"",
                "grep -rn detekt . | head",
                "bash long.sh",
                "bash moving.sh",
                "bash $scratch/away.sh",
                "bash $scratch/gate",
                "bash missing.sh",
                "./gradlew detekt; echo 'unfinished",
            )

        commands.forEach { assertThat(hook("PreToolUse", shell(it))).isEqualTo(NOTHING) }
    }

    @Test
    fun `a baseline changed only in entries about files the branch changes does not keep gradle tasks from being answered`() {
        synced.main.resolve("config").createDirectories()
        synced.main.resolve("config/baseline.xml").writeText("<ID>Marked:C.kt:x</ID>\n<ID>Marked:Elsewhere.kt:y</ID>\n")
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "baseline")
        synced.report(synced.main, ROOT_PROJECT, BASELINED_PROJECT, emptyMap())
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)

        synced.main.resolve("config/baseline.xml").writeText("<ID>Marked:Elsewhere.kt:y</ID>\n")
        val own = said(hook("PreToolUse", GRADLE))
        synced.main.resolve("config/baseline.xml").writeText("<ID>Marked:C.kt:x</ID>\n")
        val others = hook("PreToolUse", GRADLE)

        assertThat(own).contains("detekt in that command repeats analyzers")
        assertThat(others).isEqualTo(NOTHING)
    }

    @Test
    fun `nothing is said about gradle tasks when git cannot read what the branch started from`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)
        corrupt(synced.main, BEFORE)

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `nothing is said about a gradle task whose analyzer could not check a file the branch changes, and the record names the file`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(BROKEN)

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, detekt could not check $SOURCE")
    }

    @Test
    fun `nothing is said about gradle tasks while a merge is unfinished, and the record says why`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)
        synced.main.resolve(".git/MERGE_HEAD").writeText("")

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, a merge or rebase is unfinished")
    }

    @Test
    fun `a lint task is answered for a branch that changes and deletes XML resources, and not for one that changes an image`() {
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", LINTED), emptyMap())
        listOf(LAYOUT, IMAGE).forEach { synced.main.resolve(it).parent.createDirectories() }
        synced.main.resolve(OLD_LAYOUT).writeText(CLEAN_LAYOUT)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "layout")
        sync()
        branchFromHere()
        synced.main.resolve(OLD_LAYOUT).deleteExisting()
        synced.main.resolve(LAYOUT).writeText(CLEAN_LAYOUT)

        val advised = said(hook("PreToolUse", LINT_GRADLE))
        synced.main.resolve(IMAGE).writeText("not XML")
        val withImage = hook("PreToolUse", LINT_GRADLE)

        assertThat(advised).contains("lint in that command repeats analyzers that found no problems in the 1 source file this branch changes")
        assertThat(withImage).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, the branch changes $IMAGE")
    }

    @Test
    fun `a lint task is answered with what lint finds in the other configurations a deleted resource file leaves behind`() {
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", LINTED), emptyMap())
        listOf(OLD_LAYOUT, WIDE_LAYOUT).forEach {
            synced.main.resolve(it).also { file -> file.parent.createDirectories() }.writeText(CLEAN_LAYOUT)
        }
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "layouts")
        sync()
        branchFromHere()

        val whole = hook("PreToolUse", LINT_GRADLE)
        synced.main.resolve(OLD_LAYOUT).deleteExisting()
        val advised = said(hook("PreToolUse", LINT_GRADLE))

        assertThat(said(whole)).contains("found no problems")
        assertThat(advised).startsWith("entangler: the analyzers behind lint report these problems")
        assertThat(advised).endsWith("$WIDE_LAYOUT\n  1:1 lint MissingDefaultResource: has no default\n")
    }

    @Test
    fun `nothing is said about a lint task that also judges the projects its own depends on, for a branch that changes a file outside it`() {
        val judging = LINTED.replace(""""agp": "9.5.1"""", """"agp": "9.5.1", "dependencies": true""")
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", judging), emptyMap())
        sync()
        branchFromHere()
        synced.main.resolve("shared/src").createDirectories().resolve("S.kt").writeText(CLEAN)

        assertThat(hook("PreToolUse", LINT_GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, the lint of :app also judges the projects it depends on, which the branch changes")
    }

    @Test
    fun `nothing is said about gradle tasks once the sync of a changed build script has failed, and the record says the build is not synced`() {
        sync()
        branchFromHere()
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)

        hook("PreToolUse", GRADLE)
        wirings.settle(synced.worktree, "app/src/C.kt", SYNC_LIMIT)
        val after = hook("PreToolUse", GRADLE)

        assertThat(after).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, a build is not synced as the checkout is now")
    }

    @Test
    fun `nothing is said about gradle tasks when a file the branch changes cannot be read`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN + "// filler\n".repeat(120_000))

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `gradle tasks asked for while a changed build script is being synced are answered with the command that waits for the sync`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)
        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        go.deleteExisting()

        val advised = said(hook("PreToolUse", GRADLE))

        assertThat(advised).contains("nothing can be said of what detekt would find")
        assertThat(advised).containsMatch("That took \\d+ s the last time and has run for \\d+ s\\.")
        assertThat(advised).contains("find in the source files this branch changes: ${home.launcher} check ${synced.main}\n")
        letSync()
        assertThat(wirings.syncing(synced.worktree, "app/src/C.kt")).isNull()
        assertThat(hook("PreToolUse", GRADLE)).contains("found no problems")
    }

    @Test
    fun `the check command given a directory checks the files under it that the branch changes`() {
        sync()
        branchFromHere()
        synced.main.resolve(OTHER).writeText(MARKED)
        val check = Check(Worktrees(Unwatched), wirings, scheduler)

        val printed = check.print(listOf(synced.main))

        assertThat(printed).contains("$OTHER\n")
        assertThat(printed).contains("2:1 Marked")
        assertThat(printed).doesNotContain(SOURCE)
        assertThat(check.print(listOf(synced.main.resolve("gradle")))).contains("the branch changes no file here that an analyzer covers")
    }

    @Test
    fun `the check command says of a path that names nothing that there is no such file`() {
        val missing = synced.main.resolve("Gone.kt")

        assertThat(Check(Worktrees(Unwatched), wirings, scheduler).print(listOf(missing))).startsWith("$missing: no such file\n")
    }

    @Test
    fun `a file a session reads is analyzed before any edit of it, and one outside every checkout is left alone`() {
        sync()
        val read = synced.main.resolve(OTHER).also { it.writeText(MARKED) }
        val outside = synced.base.resolve("Outside.kt").also { it.writeText(MARKED) }
        marked.plans.clear()

        val inside = hook("PostToolUse", ""","tool_name":"Read","tool_input":{"file_path":"$read"}""")
        val beyond = hook("PostToolUse", ""","tool_name":"Read","tool_input":{"file_path":"$outside"}""")
        settle()

        assertThat(listOf(inside, beyond)).containsExactly(NOTHING, NOTHING)
        assertThat(marked.plans.map { it.first }.distinct()).containsExactly(read)
        assertThat(holding(hook("Stop"))).isNull()
    }

    @Test
    fun `a timed check of content says what each analyzer found in it and whether the result was kept, whatever the file holds`() {
        sync()
        val check = Check(Worktrees(Unwatched), wirings, scheduler)
        val file = synced.main.resolve(OTHER).toString()

        val first = CheckTimings.read(check.timings(file, MARKED))!!.analyses!!.single { it.analyzer == "detekt" }
        val again = CheckTimings.read(check.timings(file, MARKED))!!.analyses!!.single { it.analyzer == "detekt" }

        assertThat(first.outcome).isEqualTo("OK")
        assertThat(first.found.single()).startsWith("2:1 Marked ")
        assertThat(first.cached).isFalse()
        assertThat(first.totalMicros).isAtLeast(0)
        assertThat(again.cached).isTrue()
        assertThat(again.found).isEqualTo(first.found)
    }

    @Test
    fun `a timed check of a file outside every checkout says so and analyzes nothing`() {
        val outside = synced.base.resolve("Outside.kt")

        val timings = CheckTimings.read(Check(Worktrees(Unwatched), wirings, scheduler).timings(outside.toString(), MARKED))!!

        assertThat(timings.error).isEqualTo("$outside: not in a git checkout with a Gradle wrapper")
        assertThat(timings.analyses).isNull()
    }

    @Test
    fun `nothing is said about gradle tasks when the checkout has more new files than are listed`() {
        sync()
        branchFromHere()
        val added = synced.main.resolve("added").createDirectories()
        repeat(5_001) { added.resolve("$it.txt").writeText("") }

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `nothing is said about gradle tasks when the files hold problems the branch did not introduce`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText("$BEFORE\nclass Added\n")

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `a session that starts in a synced checkout is told which tasks the analyzers repeat, once`() {
        sync()

        val started = said(hook("SessionStart"))

        assertThat(started).contains("the analyzers behind the Gradle tasks detekt check each source file you change")
        assertThat(started).doesNotContain("lint")
        assertThat(started).doesNotContain("Compiler errors")
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `a session in a checkout whose detekt tasks resolve types is told that compiler errors are reported too`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()

        val started = said(hook("SessionStart"))

        assertThat(started).contains(
            "by name. Compiler errors in the Kotlin files you change are reported the same way, so compile through Gradle only to " +
                "check other files that use what you changed. To verify in seconds"
        )
    }

    @Test
    fun `a session in a checkout whose builds run lint is told what lint is not run on here`() {
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", LINTED), emptyMap())
        sync()

        assertThat(said(hook("SessionStart")))
            .contains("One exception: lint here reads Kotlin files, a module's own build scripts and its XML resources")
    }

    @Test
    fun `a session that starts before its checkout is synced is told at its first prompt after the sync`() {
        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(hook("SessionStart")).isEqualTo(NOTHING)
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        hook("PostToolUse", EDIT)
        letSync()
        val prompted = said(hook("UserPromptSubmit"))

        assertThat(prompted).contains("the analyzers behind the Gradle tasks detekt check each source file you change")
    }

    @Test
    fun `the report counts what a session was told and what it left in place`() {
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        letSync()
        hook("Stop")

        val report = Report.render(events.file).lines().map { it.trim().replace(Regex(" +"), " ") }

        assertThat(report).containsAtLeast(
            "events 2, sessions 1",
            "findings told to the agent: 1, withheld as unreliable: 0",
            "1 detekt Marked",
            "turn ends 1, blocked 1, findings fixed before the turn ended 0, still present 1",
        )
    }

    @Test
    fun `the report counts a finding that is gone when a later turn ends as fixed`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        hook("Stop")
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        hook("Stop")

        assertThat(Report.render(events.file)).contains("turn ends 2, blocked 1, findings fixed before the turn ended 1, still present 1")
    }

    @Test
    fun `the commands that format and check a file name it as one word when its path holds a space`() {
        sync()
        synced.main.resolve(SPACED).writeText("class TwoWords \n")

        val edited = hook("PostToolUse", SPACED_EDIT)
        settle()
        val told = edited + hook("UserPromptSubmit")

        assertThat(told).contains("To format: ${home.launcher} format '${synced.main.resolve(SPACED)}'")
        assertThat(holding(hook("Stop"))).isEqualTo(naming("'$SPACED'"))
    }

    @Test
    fun `a file outside the directory the session runs in is named by its whole path`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        val stop = CLAUDE.event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s","cwd":"${synced.main.resolve("gradle")}"}""")!!)!!

        assertThat(guidance.handle(stop).hold).isEqualTo(naming(synced.main.resolve(SOURCE).toString()))
    }

    @Test
    fun `a subagent's edit is told to the subagent and not to the session's own agent`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT + BY_A)
        settle()

        val own = hook("PostToolUse", SEARCH)
        val subagent = edited + hook("PostToolUse", SEARCH + BY_A)

        assertThat(own).isEqualTo(NOTHING)
        assertThat(subagent).contains("3:1 detekt Marked")
        assertThat(parseObject(events.file.readLines().last())!!.str("agent")).isEqualTo("a")
    }

    @Test
    fun `an event plans on its own thread the file it names, and the session's other files in that checkout are planned off it`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT + BY_B)
        synced.main.resolve(SOURCE).writeText(AFTER)
        settle()
        marked.plans.clear()

        hook("PostToolUse", EDIT + BY_A)
        settle()

        val here = marked.plans.filter { it.second === Thread.currentThread() }.map { it.first }.distinct()
        val elsewhere = marked.plans.filter { it.second !== Thread.currentThread() }.map { it.first }.distinct()
        assertThat(here).containsExactly(synced.main.resolve(SOURCE))
        assertThat(elsewhere).containsExactly(synced.main.resolve(OTHER))
    }

    @Test
    fun `a change in one checkout plans nothing again in another checkout of the session`() {
        sync()
        val there = linkedTo(synced.main).root.resolve(SOURCE)
        there.writeText(AFTER)
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"$there","old_string":"a","new_string":"b"}""" + BY_A)
        settle()
        marked.plans.clear()
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PostToolUse", CALLER_EDIT + BY_B)
        settle()

        assertThat(marked.plans.map { it.first }.distinct()).containsExactly(synced.main.resolve(OTHER))
    }

    @Test
    @Timeout(60)
    fun `while a subagent's end waits for the analysis of its file, an event of the session's own agent is answered`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        settle()
        synced.main.resolve(SOURCE).writeText(LONGER)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("SubagentStop", BY_A) }
        marked.waiting.acquire()

        val own = hook("PostToolUse", SEARCH)
        val answered = ended.isDone
        gate.countDown()

        assertThat(own).isEqualTo(NOTHING)
        assertThat(answered).isFalse()
        assertThat(holding(ended.join())).isEqualTo(naming(SOURCE))
    }

    @Test
    fun `a turn's end is not held for the file of a subagent still at work, and is for the session's own`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)

        val alone = hook("Stop")
        val listed = hook("Stop", ""","background_tasks":[{"id":"a","type":"subagent","status":"running"}]""")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)

        assertThat(alone).isEqualTo(NOTHING)
        assertThat(listed).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER))
    }

    @Test
    fun `a subagent's end is held once, for its own files`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)

        val first = hook("SubagentStop", BY_A)
        val second = hook("SubagentStop", BY_A + ENDING_AGAIN)

        assertThat(first).isEqualTo("""{"hookSpecificOutput":{"hookEventName":"SubagentStop","additionalContext":"${naming(SOURCE)}"}}""")
        assertThat(second).isEqualTo(NOTHING)
    }

    @Test
    fun `what a subagent leaves when it stops is told to the session's own agent at its next tool call, once`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT + BY_A)
        settle()
        assertThat(edited + hook("PostToolUse", SEARCH + BY_A)).contains("3:1 detekt Marked")
        assertThat(holding(hook("SubagentStop", BY_A))).isNotNull()
        hook("SubagentStop", BY_A + ENDING_AGAIN)

        val next = said(hook("PostToolUse", SEARCH))

        assertThat(next).contains("$SOURCE\n  3:1 detekt Marked")
        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
    }

    @Test
    fun `what a subagent leaves when it stops holds the session's turn`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        assertThat(hook("Stop")).isEqualTo(NOTHING)

        hook("SubagentStop", BY_A + ENDING_AGAIN)

        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE))
    }

    @Test
    fun `a subagent the harness no longer lists as running has stopped`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)

        assertThat(holding(hook("Stop", ""","background_tasks":[]"""))).isEqualTo(naming(SOURCE))
    }

    @Test
    fun `each of two subagents is held for its own file, and the session for both once they have stopped`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT + BY_B)

        val first = holding(hook("SubagentStop", BY_A))
        hook("SubagentStop", BY_A + ENDING_AGAIN)
        val between = holding(hook("Stop"))
        val second = holding(hook("SubagentStop", BY_B))
        hook("SubagentStop", BY_B + ENDING_AGAIN)

        assertThat(first).isEqualTo(naming(SOURCE))
        assertThat(between).isEqualTo(naming(SOURCE))
        assertThat(second).isEqualTo(naming(OTHER))
        assertThat(holding(hook("Stop")))
            .contains("2 files have static-analysis findings from this session. Run ${home.launcher} check $SOURCE $OTHER and")
    }

    @Test
    fun `a file a subagent's shell command changes is the subagent's`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL + BY_A)
        looked()

        val own = hook("Stop")
        val told = said(hook("PreToolUse", SHELL + BY_A))

        assertThat(own).isEqualTo(NOTHING)
        assertThat(told).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(holding(hook("SubagentStop", BY_A))).isEqualTo(naming(OTHER))
    }

    @Test
    fun `a file of the session's own agent that a subagent's shell command changes becomes the subagent's`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(CLEAN)
        hook("PostToolUse", EDIT.replace(SOURCE, OTHER))
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL + BY_A)
        looked()

        val own = hook("Stop")
        val told = said(hook("PreToolUse", SHELL + BY_A))

        assertThat(own).isEqualTo(NOTHING)
        assertThat(told).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    fun `a file a subagent's shell command changes in another checkout of the session is the subagent's`() {
        sync()
        hook("SessionStart")
        val there = linkedTo(synced.main).root
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"${there.resolve(SOURCE)}","old_string":"a","new_string":"b"}""")
        hook("PreToolUse", SHELL + BY_A)
        there.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL + BY_A)
        looked()

        val own = hook("Stop")
        val held = hook("SubagentStop", BY_A)

        assertThat(own).isEqualTo(NOTHING)
        assertThat(held).contains(OTHER)
    }

    @Test
    fun `a file changed by a subagent's shell command that is still running is the subagent's at the turn's end`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SEARCH)

        val own = hook("Stop")
        hook("PostToolUse", SHELL + BY_A)

        assertThat(own).isEqualTo(NOTHING)
        assertThat(holding(hook("SubagentStop", BY_A))).isEqualTo(naming(OTHER))
    }

    @Test
    fun `a file the session's own shell command changes after a subagent's has ended is the session's`() {
        sync()
        hook("SessionStart")
        hook("PostToolUse", SHELL + BY_A)
        looked()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(hook("SubagentStop", BY_A)).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER))
    }

    @Test
    fun `nothing is said or recorded while the mode is off`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        settings.mode("off")

        assertThat(hook("PostToolUse", EDIT)).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(events.file.exists()).isFalse()
    }
}
