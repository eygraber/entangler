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
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.cli.Format
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val UNTIDY = "class A  \n"
private const val TIDY = "class A\n"
private const val NONE = "entangler: format passed: 0 files, 0 rewritten, 0 with problems left, 0 not formatted\n"
private const val UNABLE = "entangler: format incomplete: 1 file, 0 rewritten, 0 with problems left, 1 not formatted\n"

private fun passed(rewritten: Int): String =
    "entangler: format passed: 1 file, $rewritten rewritten, 0 with problems left, 0 not formatted\n"

class FormatTest {
    private val synced = SyncedRepository()
    private val file = synced.main.resolve("app/src/A.kt").also { it.parent.createDirectories() }
    private val seen = mutableListOf<Target>()

    private fun format(formatter: (Target) -> Formatting): Format =
        Format(
            Worktrees(Unwatched),
            synced.wirings(),
            listOf({ Formatting.NotCovered }, { target -> formatter(target.also(seen::add)) })
        )

    private fun rewrite(formatter: (Target) -> Formatting): String =
        format(formatter).rewrite(listOf(file))

    private fun tidying(target: Target): Formatting =
        if (target.relPath.endsWith(".kt") || target.relPath.endsWith(".sh")) {
            Formatting.Done(target.content.replace("  \n", "\n"), emptyList())
        } else {
            Formatting.NotCovered
        }

    /** Sets the checkout's current commit as the point where its branch diverged from the default branch. */
    private fun branchFromHere() {
        synced.git("update-ref", "refs/remotes/origin/main", "HEAD")
        synced.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    }

    @Test
    fun `a file the formatter would change is rewritten as the first formatter that covers it leaves it`() {
        file.writeText(UNTIDY)

        assertThat(rewrite { Formatting.Done(TIDY, emptyList()) }).isEqualTo("app/src/A.kt: formatted\n${passed(1)}")

        assertThat(file.readText()).isEqualTo(TIDY)
        assertThat(seen.single().relPath).isEqualTo("app/src/A.kt")
        assertThat(seen.single().content).isEqualTo(UNTIDY)
    }

    @Test
    fun `a file that is formatted already is not written`() {
        file.writeText(TIDY)
        val written = Files.getLastModifiedTime(file)

        assertThat(rewrite { Formatting.Done(TIDY, emptyList()) }).isEqualTo("app/src/A.kt: already formatted\n${passed(0)}")

        assertThat(Files.getLastModifiedTime(file)).isEqualTo(written)
    }

    @Test
    fun `a file that changes while it is being formatted is left as it is`() {
        file.writeText(UNTIDY)

        val said =
            rewrite {
                file.writeText("class Other\n")
                Formatting.Done(TIDY, emptyList())
            }

        assertThat(said).isEqualTo(
            "app/src/A.kt: changed while it was being formatted, so it was left as it is. Run the command again.\n$UNABLE"
        )
        assertThat(file.readText()).isEqualTo("class Other\n")
    }

    @Test
    fun `what formatting cannot correct is listed with the line it is on`() {
        file.writeText(UNTIDY)
        val wildcard = Finding("spotless", UNFORMATTED, "no wildcard imports", 1, 1)

        assertThat(rewrite { Formatting.Done(TIDY, listOf(wildcard)) })
            .isEqualTo(
                "app/src/A.kt: formatted, but formatting cannot correct:\n  format: no wildcard imports\n    class A\n" +
                    "entangler: format found problems: 1 file, 1 rewritten, 1 with problems left, 0 not formatted\n"
            )
    }

    @Test
    fun `a file no formatter covers, one a formatter cannot work on, and one outside every checkout are left alone`() {
        file.writeText(UNTIDY)
        val outside = synced.base.resolve("loose/B.kt")

        assertThat(rewrite { Formatting.NotCovered }).isEqualTo("app/src/A.kt: no formatter of the build covers this file\n${passed(0)}")
        assertThat(rewrite { Formatting.Unable("the step is not fetched") }).isEqualTo("app/src/A.kt: the step is not fetched\n$UNABLE")
        assertThat(rewrite { error("broke") }).startsWith("app/src/A.kt: java.lang.IllegalStateException: broke")
        assertThat(rewrite { error("broke") }).endsWith("\n$UNABLE")
        assertThat(Format(Worktrees(Unwatched), synced.wirings(), emptyList()).rewrite(listOf(outside))).isEqualTo(
            "$outside: not in a git checkout with a Gradle wrapper\n" +
                "entangler: format failed: 0 files, 0 rewritten, 0 with problems left, 0 not formatted, 1 path not reached\n"
        )
        assertThat(file.readText()).isEqualTo(UNTIDY)
    }

    @Test
    fun `a directory stands for the files under it that the branch changes and a formatter covers, and one named besides is formatted once`() {
        branchFromHere()
        file.writeText(UNTIDY)
        val other = synced.main.resolve("app/src/B.kt").also { it.writeText(UNTIDY) }
        val notes = synced.main.resolve("app/notes.txt").also { it.writeText(UNTIDY) }
        val script = synced.main.resolve("app/run.sh").also { it.writeText(UNTIDY) }
        synced.main.resolve("app/large.sh").writeText(UNTIDY + "# filler\n".repeat(120_000))
        synced.git("add", "app/src/A.kt")
        synced.git("commit", "--quiet", "-m", "one")

        val said = format(::tidying).rewrite(listOf(synced.main.resolve("app"), other))

        assertThat(said.lines()).containsExactly(
            "app/src/A.kt: formatted",
            "app/run.sh: formatted",
            "app/src/B.kt: formatted",
            "entangler: format passed: 3 files, 3 rewritten, 0 with problems left, 0 not formatted",
            "",
        )
        assertThat(listOf(file, other, script, notes).map { it.readText() }).containsExactly(TIDY, TIDY, TIDY, UNTIDY).inOrder()
    }

    @Test
    fun `a directory the branch changes no file under that a formatter covers has nothing to format`() {
        branchFromHere()
        val said = "the branch changes no file here that a formatter covers\n$NONE"
        val docs = synced.main.resolve("docs").createDirectories()

        val unchanged = format(::tidying).rewrite(listOf(synced.main))
        docs.resolve("notes.md").writeText(UNTIDY)
        val uncovered = format(::tidying).rewrite(listOf(docs))

        assertThat(unchanged).isEqualTo("${synced.main}: $said")
        assertThat(uncovered).isEqualTo("$docs: $said")
    }

    @Test
    fun `a file that is named and cannot be read is not formatted, and the command fails`() {
        file.writeText(UNTIDY)
        Files.setPosixFilePermissions(file, emptySet())
        assumeFalse(Files.isReadable(file))

        assertThat(format(::tidying).rewrite(listOf(file))).isEqualTo(
            "$file: unreadable\nentangler: format failed: 0 files, 0 rewritten, 0 with problems left, 0 not formatted, 1 path not reached\n"
        )
    }

    @Test
    fun `a directory of a checkout whose branch has nothing to be compared with has its uncommitted changes formatted and fails`() {
        file.writeText(UNTIDY)
        val said = "${synced.main}: git names no default branch of origin to compare with, so only uncommitted changes were read\n"
        val ending = "entangler: format failed: 1 file, 1 rewritten, 0 with problems left, 0 not formatted, 1 path not reached\n"
        val outside = synced.base

        assertThat(format(::tidying).rewrite(listOf(synced.main))).isEqualTo("${said}app/src/A.kt: formatted\n$ending")
        assertThat(format(::tidying).rewrite(listOf(synced.main.resolve("gradle")))).startsWith("${synced.main.resolve("gradle")}: git names")
        assertThat(format(::tidying).rewrite(listOf(outside))).startsWith("$outside: not in a git checkout with a Gradle wrapper\n")
        assertThat(file.readText()).isEqualTo(TIDY)
    }
}
