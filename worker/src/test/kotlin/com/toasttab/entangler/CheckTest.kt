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
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.cli.Check
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val TIDY = "class A\n"
private const val ASSERTING = "class B {\n    val b = name!!\n    val c = other!!\n}\n"
private const val NAMED = "Next: name paths that exist in a checkout, then run it again."
private const val LISTED = "Next: name the files to check, then run it again."
private const val PASSED = "entangler: check passed: 1 file, 0 findings, 0 files not analyzed\n"

/**
 * Stands in for an analyzer of Kotlin files and of shell scripts, as a build's Spotless may format any kind of file: reports
 * every line that asserts a value is not null. It cannot run on content
 * that says it is `unbuilt`, does not compile content that says it is `broken`, and fails on content that says it `crashes`.
 * Content names what it lacks in lines of its own: `// task <path>` a Gradle task that builds it, `// sync` a sync of the build,
 * `// error <message>` a compiler error on that line and `// rebuilt` a build that rewrote its classes under the run.
 */
private class Reading : Analyzer {
    override val id = "reading"

    override fun plan(target: Target): Plan =
        when {
            !target.relPath.endsWith(".kt") && !target.relPath.endsWith(".sh") -> Plan.NotApplicable

            "unbuilt" in target.content -> Plan.Skip("classpath", "nothing is built yet", tasks(target.content), "// sync" in target.content)

            else ->
                Plan.Run("reading", null) {
                    val found =
                        target.content.lines().mapIndexedNotNull { index, line ->
                            if ("!!" in line) Finding("reading", "Asserted", "asserts a value is not null", index + 1, 1) else null
                        }
                    val errors =
                        target.content.lines().mapIndexedNotNull { index, line ->
                            line.substringAfter("// error ", "").takeIf(String::isNotEmpty)?.let {
                                Finding("kotlin", "UNRESOLVED", it, index + 1, 4)
                            }
                        }
                    when {
                        errors.isNotEmpty() ->
                            Verdict(
                                Outcome.DEGRADED,
                                found,
                                "${errors.size} compiler errors, first at 1:4",
                                compiler = errors,
                                doubt = "the build may have code yet to generate".takeIf { "generated" in target.content },
                                unbuilt = listOfNotNull(FIXTURES.takeIf { "Fixture" in target.content }),
                            )

                        "// rebuilt" in target.content ->
                            Verdict(
                                Outcome.FAILED,
                                emptyList(),
                                "a build was rewriting the classes",
                                unsettled = true
                            )

                        "broken" in target.content -> Verdict(Outcome.DEGRADED, emptyList(), "not built here")

                        "crashes" in target.content -> Verdict(Outcome.FAILED, emptyList(), "the run ended early")

                        else -> Verdict(Outcome.OK, found)
                    }
                }
        }
}

private val FIXTURES = Unbuilt("lib", "debug test fixtures", emptyList(), ":lib:compileDebugTestFixturesKotlin", "tools")

private fun tasks(content: String): List<String> =
    content.lines().mapNotNull { line -> line.substringAfter("// task ", "").takeIf(String::isNotEmpty) }

class CheckTest {
    private val synced = SyncedRepository()
    private val home = synced.home
    private val scheduler =
        Scheduler(
            analyzers = listOf(Reading()),
            cache = ResultCache(100),
            warmUpRuns = 0,
            stats = Stats(Journal(home.logs, "stats"), InstantSource.system()) { _, failure -> throw failure },
            history = SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            holders = Holders(8),
            now = ::monotonic,
            deadlines = Never,
            runLimit = Duration.ofMinutes(5),
            stalled = {},
            ended = {},
            onError = { _, failure -> throw failure },
        )
    private val check = Check(Worktrees(Unwatched), synced.wirings(), scheduler)
    private val sources = synced.main.resolve("app/src").createDirectories()

    private fun source(name: String, content: String): Path =
        sources.resolve(name).also { it.writeText(content) }

    /** Makes the commit the checkout is at the one its branch left the default branch at. */
    private fun branchFromHere() {
        synced.git("update-ref", "refs/remotes/origin/main", "HEAD")
        synced.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    }

    @Test
    fun `a check in which every analyzer answered and found nothing ends with a line that says it passed`() {
        val printed = check.print(listOf(source("A.kt", TIDY), source("notes.txt", "no analyzer covers this\n")))

        assertThat(printed).startsWith("app/src/A.kt\n  reading    OK ")
        assertThat(printed).endsWith("app/src/notes.txt\nentangler: check passed: 2 files, 0 findings, 0 files not analyzed\n")
    }

    @Test
    fun `a check that finds something ends with a line that says so and counts the findings`() {
        val printed = check.print(listOf(source("A.kt", TIDY), source("B.kt", ASSERTING)))

        assertThat(printed).contains("    2:1 Asserted: asserts a value is not null\n")
        assertThat(printed).endsWith("\nentangler: check found problems: 2 files, 2 findings, 0 files not analyzed\n")
    }

    @Test
    fun `a file an analyzer that covers it could not run on, compile or finish counts as not analyzed`() {
        val files = listOf(source("A.kt", "// unbuilt\n"), source("B.kt", "// broken\n"), source("C.kt", "// crashes\n"), source("D.kt", TIDY))

        val printed = check.print(files)

        assertThat(printed).contains("SKIPPED   0.0 ms    nothing is built yet\n")
        assertThat(printed).endsWith("\nentangler: check incomplete: 4 files, 0 findings, 3 files not analyzed\n")
        assertThat(check.print(files + listOf(source("E.kt", ASSERTING))))
            .endsWith("\nentangler: check found problems: 5 files, 2 findings, 3 files not analyzed\n")
    }

    @Test
    fun `a file whose build could not be synced as the checkout is now counts as not analyzed, and one no analyzer covers does not`() {
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)

        val printed = check.print(listOf(source("A.kt", TIDY), source("notes.txt", "")))

        assertThat(
            printed
        ).contains("app/src/A.kt\n  not synced: its build logic has no synced model, so the analyzers read the build as it was\n")
        assertThat(printed).endsWith(
            "app/src/notes.txt\nentangler: check incomplete: 2 files, 0 findings, 1 file not analyzed. Next: run entangle sync, then run it again.\n"
        )
    }

    @Test
    fun `a path that names nothing or is outside every checkout fails the check, whatever the files beside it hold`() {
        val gone = sources.resolve("Gone.kt")
        val outside = synced.base.resolve("Outside.kt").also { it.writeText(TIDY) }

        val printed = check.print(listOf(gone, outside, source("B.kt", ASSERTING)))

        assertThat(printed).startsWith("$gone: no such file\n$outside: not in a git checkout with a Gradle wrapper\napp/src/B.kt\n")
        assertThat(printed).endsWith("\nentangler: check failed: 1 file, 2 findings, 0 files not analyzed, 2 paths not checked. $NAMED\n")
    }

    @Test
    fun `a file named twice, or named and under a directory that is named, is checked once`() {
        branchFromHere()
        val file = source("A.kt", TIDY)

        val printed = check.print(listOf(file, synced.main, file))

        assertThat(printed.lines().filter { it == "app/src/A.kt" }).hasSize(1)
        assertThat(printed).endsWith(PASSED)
    }

    @Test
    fun `a directory stands for every file the branch changes under it that an analyzer covers, of whatever kind`() {
        branchFromHere()
        source("A.kt", TIDY)
        synced.main.resolve("tools").createDirectories().resolve("run.sh").writeText(ASSERTING)
        synced.main.resolve("tools/large.sh").writeText(ASSERTING + "# filler\n".repeat(120_000))
        synced.main.resolve("docs").createDirectories().resolve("notes.md").writeText(ASSERTING)

        val printed = check.print(listOf(synced.main))

        assertThat(printed.lines().filter { !it.startsWith(" ") }).containsExactly(
            "app/src/A.kt",
            "tools/run.sh",
            "entangler: check found problems: 2 files, 2 findings, 0 files not analyzed",
            "",
        )
    }

    @Test
    fun `a directory the branch changes no file under that an analyzer covers passes with no file checked`() {
        branchFromHere()
        val said =
            "the branch changes no file here that an analyzer covers\n" +
                "entangler: check passed: 0 files, 0 findings, 0 files not analyzed\n"
        val docs = synced.main.resolve("docs").createDirectories()

        val unchanged = check.print(listOf(synced.main))
        docs.resolve("notes.md").writeText(ASSERTING)
        val uncovered = check.print(listOf(docs))

        assertThat(unchanged).isEqualTo("${synced.main}: $said")
        assertThat(uncovered).isEqualTo("$docs: $said")
    }

    @Test
    fun `a file that is named and no analyzer covers is printed and counted, and one that cannot be read fails the check`() {
        val notes = source("notes.md", ASSERTING)
        val locked = source("Locked.kt", TIDY)
        Files.setPosixFilePermissions(locked, emptySet())
        assumeFalse(Files.isReadable(locked))

        val printed = check.print(listOf(notes, locked))

        assertThat(printed).isEqualTo(
            "app/src/notes.md\n$locked: unreadable\n" +
                "entangler: check failed: 1 file, 0 findings, 0 files not analyzed, 1 path not checked. $NAMED\n"
        )
    }

    @Test
    fun `a directory of a checkout whose branch has nothing to be compared with has its uncommitted changes checked and fails`() {
        source("A.kt", TIDY)
        val said = "${synced.main}: git names no default branch of origin to compare with, so only uncommitted changes were read\n"

        val printed = check.print(listOf(synced.main))

        assertThat(printed).startsWith("${said}app/src/A.kt\n")
        assertThat(printed).endsWith("\nentangler: check failed: 1 file, 0 findings, 0 files not analyzed, 1 path not checked. $LISTED\n")
        assertThat(check.print(listOf(synced.main.resolve("gradle")))).startsWith("${synced.main.resolve("gradle")}: git names no default")
    }

    @Test
    fun `a directory of a checkout with more new files than git lists fails`() {
        branchFromHere()
        val added = synced.main.resolve("added").createDirectories()
        repeat(5_001) { added.resolve("$it.txt").writeText("") }

        val printed = check.print(listOf(synced.main))

        assertThat(
            printed
        ).startsWith("${synced.main}: git lists only some of the new files here, so not every file the branch changes was read\n")
        assertThat(printed).endsWith("entangler: check failed: 0 files, 0 findings, 0 files not analyzed, 1 path not checked. $LISTED\n")
    }

    @Test
    fun `a directory outside every checkout fails`() {
        assertThat(check.print(listOf(synced.base))).isEqualTo(
            "${synced.base}: not in a git checkout with a Gradle wrapper\n" +
                "entangler: check failed: 0 files, 0 findings, 0 files not analyzed, 1 path not checked. $NAMED\n"
        )
    }

    @Test
    fun `every compiler error is printed under its analyzer's line as findings are, and counted in the last line`() {
        val errors = (1..5).joinToString("") { "val v$it = gone$it() // error Unresolved reference 'gone$it'.\n" }
        val file = source("A.kt", errors + "val asserted = name!!\n")

        val printed = check.print(listOf(file))

        assertThat(printed.lines().drop(1).map { it.replace(Regex("""\d+\.\d ms +"""), "") })
            .containsExactly(
                "  reading    DEGRADED  5 compiler errors, first at 1:4",
                "    6:1 Asserted: asserts a value is not null",
                "    1:4 UNRESOLVED: Unresolved reference 'gone1'.",
                "    2:4 UNRESOLVED: Unresolved reference 'gone2'.",
                "    3:4 UNRESOLVED: Unresolved reference 'gone3'.",
                "    4:4 UNRESOLVED: Unresolved reference 'gone4'.",
                "    5:4 UNRESOLVED: Unresolved reference 'gone5'.",
                "entangler: check found problems: 1 file, 1 finding, 1 file not analyzed, 5 compiler errors",
                "",
            )
            .inOrder()
    }

    @Test
    fun `compiler errors a build may not report are printed with why, and a file that has them is not analyzed`() {
        val file = source("A.kt", "// generated\nval made = Made() // error Unresolved reference 'Made'.\n")

        val printed = check.print(listOf(file))

        assertThat(printed).contains(
            "1 compiler errors, first at 1:4 A build may not report these errors: the build may have code yet to generate.\n" +
                "    2:4 UNRESOLVED: Unresolved reference 'Made'.\n"
        )
        assertThat(printed).endsWith("entangler: check incomplete: 1 file, 0 findings, 1 file not analyzed, 1 compiler error\n")
    }

    @Test
    fun `an incomplete check says in its last line which Gradle tasks the analyzers named, each once and the first of many`() {
        val one = source("A.kt", "// unbuilt\n// task :app:generateDebugAndroidTestLintModel\n")
        val same = source("B.kt", "// unbuilt\n// task :app:generateDebugAndroidTestLintModel\n// task :rules:jar\n")
        val fixtures = source("C.kt", "val fixture = Fixture() // error Unresolved reference 'Fixture'.\n")
        val many = source("D.kt", "// unbuilt\n" + (1..3).joinToString("") { "// task :lib$it:jar\n" })
        val counts = "entangler: check incomplete: 3 files, 0 findings, 3 files not analyzed, 1 compiler error"
        val tasks = ":app:generateDebugAndroidTestLintModel, :rules:jar, :lib:compileDebugTestFixturesKotlin in the build at tools"

        assertThat(check.print(listOf(one, same, fixtures))).endsWith("\n$counts. Next: run $tasks with Gradle, then run it again.\n")
        assertThat(check.print(listOf(one, same, fixtures, many))).endsWith(
            "4 files not analyzed, 1 compiler error. Next: run $tasks, :lib1:jar and 2 more with Gradle, then run it again.\n"
        )
    }

    @Test
    fun `an incomplete check says in its last line that a sync or the end of a build is what it takes, and nothing when no note names a step`() {
        val unsynced = source("A.kt", "// unbuilt\n// sync\n// task :app:jar\n")
        val rebuilt = source("B.kt", "// rebuilt\n")
        val unnamed = source("C.kt", "// crashes\n")

        assertThat(check.print(listOf(unsynced, rebuilt))).endsWith(
            "2 files not analyzed. Next: run :app:jar with Gradle; run entangle sync; let the build that is running end, then run it again.\n"
        )
        assertThat(check.print(listOf(unnamed))).endsWith("entangler: check incomplete: 1 file, 0 findings, 1 file not analyzed\n")
        assertThat(check.print(listOf(unsynced, source("D.kt", ASSERTING))))
            .endsWith("entangler: check found problems: 2 files, 2 findings, 1 file not analyzed\n")
    }
}
