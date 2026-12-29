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
import com.toasttab.entangler.harness.await
import com.toasttab.entangler.workspace.gitDirectory
import com.toasttab.entangler.workspace.operationUnderWay
import com.toasttab.entangler.workspace.output
import com.toasttab.entangler.workspace.readBranchChanges
import com.toasttab.entangler.workspace.readCommitsSince
import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readHead
import com.toasttab.entangler.workspace.readSurvey
import com.toasttab.entangler.workspace.readTreeState
import com.toasttab.entangler.workspace.rewriting
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.io.path.writeText

private fun git(root: Path, vararg args: String) {
    git(root, args.toList())
}

private fun repository(): Path {
    val root = Files.createTempDirectory("tree-state")
    git(root, "init", "--quiet")
    root.resolve("src").createDirectories()
    root.resolve("src/Kept.kt").writeText("class Kept\n")
    root.resolve("src/Gone.kt").writeText("class Gone\n")
    root.resolve("src/Old Name.kt").writeText("class Renamed\n")
    root.resolve(".gitignore").writeText("build/\n")
    git(root, "add", ".")
    git(root, "commit", "--quiet", "-m", "first")
    return root
}

class TreeStateTest {
    @Test
    fun `an unchanged tree lists nothing`() {
        assertThat(readTreeState(repository())!!.present).isEmpty()
    }

    @Test
    fun `lists the changed, new and renamed files that exist`() {
        val root = repository()
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        root.resolve("src/New File.kt").writeText("class New\n")
        root.resolve("src/Gone.kt").deleteExisting()
        git(root, "mv", "src/Old Name.kt", "src/New Name.kt")
        assertThat(readTreeState(root)!!.present.toSet()).containsExactly("src/Kept.kt", "src/New File.kt", "src/New Name.kt")
    }

    @Test
    fun `lists the files inside a new directory, without the ignored ones`() {
        val root = repository()
        root.resolve("new module/src/deep").createDirectories()
        root.resolve("new module/build").createDirectories()
        root.resolve("new module/src/First.kt").writeText("class First\n")
        root.resolve("new module/src/deep/Second.kt").writeText("class Second\n")
        root.resolve("new module/build/Generated.kt").writeText("class Generated\n")
        assertThat(readTreeState(root)!!.present.toSet()).containsExactly("new module/src/First.kt", "new module/src/deep/Second.kt")
    }

    @Test
    fun `a listing of new files that was cut short says so`() {
        val root = repository()
        val added = root.resolve("added").createDirectories()
        repeat(5_001) { added.resolve("$it.txt").writeText("") }

        val state = readTreeState(root)!!

        assertThat(state.present).hasSize(5_000)
        assertThat(state.whole).isFalse()
        assertThat(readTreeState(repository())!!.whole).isTrue()
    }

    @Test
    fun `reads what several files hold at the commit`() {
        val root = repository()
        root.resolve("src/Kept.kt").writeText("class Changed\n")
        val committed = readCommitted(root, "HEAD", listOf("src/Missing.kt", "src/Kept.kt", "src", "src/Old Name.kt", "src/Also Missing.kt"))
        assertThat(committed).containsExactlyEntriesIn(mapOf("src/Kept.kt" to "class Kept\n", "src/Old Name.kt" to "class Renamed\n"))
    }

    @Test
    fun `what files held at a commit is unknown when git cannot say`() {
        assertThat(readCommitted(Files.createTempDirectory("not-a-repository"), "HEAD", listOf("src/Kept.kt"))).isNull()
    }

    @Test
    fun `a file the commit holds and git cannot read is not taken for one it lacks`() {
        val root = repository()
        corrupt(root, "class Kept\n")

        assertThat(readCommitted(root, "HEAD", listOf("src/Kept.kt", "src/Missing.kt"))).isNull()
    }

    @Test
    fun `files committed here are taken in so many at a time, and the commit is passed once all of them are`() {
        val root = repository()
        val start = readHead(root)!!
        val entered = FileTime.from(Instant.now())
        repeat(45) { root.resolve("src/Many$it.kt").writeText("class Many$it\n") }
        git(root, "add", ".")
        git(root, "commit", "--quiet", "-m", "many")

        val first = readSurvey(root, start, entered, emptyMap())!!
        val second = readSurvey(root, first.commit, entered, first.modified)!!

        assertThat(first.changed).hasSize(40)
        assertThat(first.commit).isEqualTo(start)
        assertThat(second.changed).hasSize(5)
        assertThat(second.changed.keys).containsNoneIn(first.changed.keys)
        assertThat(second.commit).isEqualTo(readHead(root))
    }

    @Test
    fun `a command that does not end in time is ended along with what it started`() {
        val pid = Files.createTempDirectory("started").resolve("pid")

        val printed = output(listOf("sh", "-c", "sleep 60 & echo ${'$'}! > '$pid'; wait"), emptyMap(), null, Duration.ofSeconds(2))

        assertThat(printed).isNull()
        await { ProcessHandle.of(pid.readText().trim().toLong()).map { !it.isAlive }.orElse(true) }
    }

    @Test
    fun `a command that closes its output and runs on is not waited for past the limit`() {
        val printed = output(listOf("sh", "-c", "echo printed; exec >&-; exec sleep 60"), emptyMap(), null, Duration.ofMillis(500))

        assertThat(printed).isNull()
    }

    @Test
    fun `a command that ends without reading what it is given prints what it prints all the same`() {
        val printed = output(listOf("sh", "-c", "echo printed"), emptyMap(), ByteArray(4 * 1024 * 1024), Duration.ofMinutes(2))

        assertThat(printed?.decodeToString()).isEqualTo("printed\n")
    }

    @Test
    fun `a command whose output stays open after it ends is not waited for past the limit`() {
        val printed = output(listOf("sh", "-c", "(sleep 30 &); echo printed"), emptyMap(), null, Duration.ofMillis(500))

        assertThat(printed).isNull()
    }

    @Test
    fun `commits made since a known commit are listed oldest first with the files they changed`() {
        val root = repository()
        val start = readHead(root)!!
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "second")
        root.resolve("src/Added.kt").writeText("class Added\n")
        root.resolve("src/Gone.kt").deleteExisting()
        git(root, "add", ".")
        git(root, "commit", "--quiet", "-m", "third")

        val commits = readCommitsSince(root, start)

        assertThat(commits.map { it.files }).containsExactly(listOf("src/Kept.kt"), listOf("src/Added.kt")).inOrder()
        assertThat(commits.last().id).isEqualTo(readHead(root))
        assertThat(readTreeState(root)!!.commit).isEqualTo(readHead(root))
        assertThat(readCommitted(root, "${commits.first().id}^", listOf("src/Kept.kt", "src/Added.kt")))
            .containsExactlyEntriesIn(mapOf("src/Kept.kt" to "class Kept\n"))
    }

    @Test
    fun `no commit is listed since a commit that git's record of where the checkout has been does not reach`() {
        val root = repository()
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "second")

        assertThat(readCommitsSince(root, "0".repeat(40))).isEmpty()
    }

    @Test
    fun `moving to another branch is not a commit made here`() {
        val root = repository()
        val start = readHead(root)!!
        git(root, "checkout", "--quiet", "-b", "other")
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "on other")
        val other = readHead(root)!!
        git(root, "checkout", "--quiet", "-")
        git(root, "merge", "--quiet", "--ff-only", "other")

        assertThat(readCommitsSince(root, start).flatMap { it.files }).isEmpty()
        assertThat(readCommitsSince(root, other)).isEmpty()
    }

    @Test
    fun `a merge stopped by a conflict is under way until it ends, in a linked worktree too`() {
        val main = repository()
        val root = Files.createTempDirectory("linked").resolve("worktree")
        git(main, "worktree", "add", "--quiet", "-b", "here", root.toString())
        git(main, "checkout", "--quiet", "-b", "other")
        main.resolve("src/Kept.kt").writeText("class Kept { val other = 1 }\n")
        git(main, "commit", "--quiet", "-am", "on other")
        root.resolve("src/Kept.kt").writeText("class Kept { val here = 1 }\n")
        git(root, "commit", "--quiet", "-am", "here")
        assertThat(operationUnderWay(root)).isFalse()

        assertThrows<IllegalStateException> { git(root, "merge", "--quiet", "other") }

        assertThat(operationUnderWay(root)).isTrue()
        assertThat(operationUnderWay(main)).isFalse()
        git(root, "merge", "--abort")
        assertThat(operationUnderWay(root)).isFalse()
    }

    @Test
    fun `git rewrites a checkout while its index is locked, in a linked worktree too`() {
        val main = repository()
        val root = Files.createTempDirectory("linked").resolve("worktree")
        git(main, "worktree", "add", "--quiet", "-b", "here", root.toString())
        val lock = main.resolve(".git/worktrees/worktree/index.lock")
        assertThat(rewriting(root)).isFalse()

        lock.writeText("")

        assertThat(rewriting(root)).isTrue()
        assertThat(rewriting(main)).isFalse()
        lock.deleteExisting()
        assertThat(rewriting(root)).isFalse()
        main.resolve(".git/index.lock").writeText("")
        assertThat(rewriting(main)).isTrue()
    }

    @Test
    fun `a branch changes what differs from where it left the default branch, committed or not`() {
        val origin = repository()
        val root = Files.createTempDirectory("clone")
        git(root, "clone", "--quiet", origin.toString(), ".")
        git(root, "checkout", "--quiet", "-b", "feature")
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "on feature")
        root.resolve("src/New.kt").writeText("class New\n")

        val changes = readBranchChanges(root, readTreeState(root)!!)!!

        assertThat(changes.files.toSet()).containsExactly("src/Kept.kt", "src/New.kt")
        assertThat(readCommitted(root, changes.base, changes.files)).containsExactlyEntriesIn(mapOf("src/Kept.kt" to "class Kept\n"))
    }

    @Test
    fun `a repository without a default branch on origin has no branch changes`() {
        val root = repository()

        assertThat(readBranchChanges(root, readTreeState(root)!!)).isNull()
    }

    @Test
    fun `a directory outside any repository has no state`() {
        assertThat(readTreeState(Files.createTempDirectory("not-a-repository"))).isNull()
    }

    @Test
    fun `a checkout's git directory is its own, or the one a linked worktree's file names, and a directory without either has none`() {
        val base = Files.createTempDirectory("git-directory").toRealPath()
        val main = base.resolve("main").also { it.resolve(".git").createDirectories() }
        val linked = base.resolve("linked").createDirectories().also { it.resolve(".git").writeText("gitdir: ../main/.git/worktrees/linked\n") }
        val bare = base.resolve("bare").createDirectories()
        val unnamed = base.resolve("unnamed").createDirectories().also { it.resolve(".git").writeText("no directory named\n") }

        assertThat(gitDirectory(main)).isEqualTo(main.resolve(".git"))
        assertThat(gitDirectory(linked)).isEqualTo(main.resolve(".git/worktrees/linked"))
        assertThat(gitDirectory(bare)).isNull()
        assertThat(gitDirectory(unnamed)).isNull()
    }
}
