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
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class WorktreesTest {
    private val base: Path = Files.createTempDirectory("worktrees").toRealPath()
    private val main = base.resolve("repo")
    private val linked = base.resolve("pool/slot-1")
    private val worktrees = Worktrees(Unwatched)

    init {
        main.resolve(".git/worktrees/slot-1").createDirectories()
        linked.createDirectories()
        main.resolve(".git/worktrees/slot-1/gitdir").writeText("$linked/.git\n")
        linked.resolve(".git").writeText("gitdir: $main/.git/worktrees/slot-1\n")
        listOf(main, linked).forEach { it.resolve("gradlew").writeText("") }
    }

    private fun named(command: String): List<Path> =
        concerned(command, null)

    private fun concerned(command: String, directory: Path?): List<Path> =
        worktrees.concerned(command, directory).map { it.root }

    private fun ranIn(command: String, directory: Path): Path? =
        worktrees.ranIn(command, directory)?.root

    @Test
    fun `a file belongs to the closest checkout above it`() {
        val (worktree, relPath) = worktrees.find(main.resolve("app/src/A.kt"))!!

        assertThat(worktree.root).isEqualTo(main)
        assertThat(relPath).isEqualTo("app/src/A.kt")
    }

    @Test
    fun `a linked worktree belongs to the repository of its main checkout`() {
        val worktree = worktrees.at(linked.resolve("app"))!!

        assertThat(worktree.root).isEqualTo(linked)
        assertThat(worktree.repo.main).isEqualTo(main)
        assertThat(worktree.buildRoots()).containsExactly(linked, main).inOrder()
    }

    @Test
    fun `a worktree git made belongs to the repository of its main checkout`() {
        val repository = base.resolve("made").createDirectories()
        git(repository, listOf("init", "--quiet"))
        repository.resolve("gradlew").writeText("")
        git(repository, listOf("add", "."))
        git(repository, listOf("commit", "--quiet", "-m", "first"))
        val added = base.resolve("added")
        git(repository, listOf("worktree", "add", "--quiet", "-b", "here", added.toString()))

        val worktree = worktrees.at(added.resolve("app"))!!

        assertThat(worktree.root).isEqualTo(added)
        assertThat(worktree.repo.main).isEqualTo(repository)
        assertThat(worktree.repo.checkouts()).containsExactly(repository, added)
    }

    @Test
    fun `a repository's worktrees are read again when git's bookkeeping of them is told to have changed`() {
        val watching = FakeWatching()
        val repo = Worktrees(watching).at(main)!!.repo
        val before = repo.checkouts()
        val added = base.resolve("pool/slot-3")
        main.resolve(".git/worktrees/slot-3").createDirectories()
        added.createDirectories()
        main.resolve(".git/worktrees/slot-3/gitdir").writeText("$added/.git\n")
        val untold = repo.checkouts()

        watching.change(main.resolve(".git/worktrees/slot-3"))

        assertThat(before).containsExactly(main, linked)
        assertThat(untold).isSameInstanceAs(before)
        assertThat(repo.checkouts()).containsExactly(main, linked, added)
    }

    @Test
    fun `a repository's first worktree is seen when git starts keeping book of worktrees`() {
        val watching = FakeWatching()
        val alone = base.resolve("alone")
        alone.resolve(".git").createDirectories()
        alone.resolve("gradlew").writeText("")
        val repo = Worktrees(watching).at(alone)!!.repo
        val before = repo.checkouts()
        val added = base.resolve("pool/first").createDirectories()
        alone.resolve(".git/worktrees/first").createDirectories()
        alone.resolve(".git/worktrees/first/gitdir").writeText("$added/.git\n")

        watching.change(alone.resolve(".git/worktrees"))

        assertThat(before).containsExactly(alone)
        assertThat(repo.checkouts()).containsExactly(alone, added)
    }

    @Test
    fun `what git writes in its directory besides its bookkeeping of worktrees leaves the worktrees as they were read`() {
        val watching = FakeWatching()
        val repo = Worktrees(watching).at(main)!!.repo
        val before = repo.checkouts()

        val told = watching.change(main.resolve(".git/index")) + watching.change(main.resolve(".git/worktrees/slot-1/HEAD"))

        assertThat(told).isEqualTo(2)
        assertThat(repo.checkouts()).isSameInstanceAs(before)
    }

    @Test
    fun `a linked worktree whose git paths are relative belongs to the repository of its main checkout`() {
        val relative = base.resolve("pool/slot-2")
        main.resolve(".git/worktrees/slot-2").createDirectories()
        relative.createDirectories()
        main.resolve(".git/worktrees/slot-2/gitdir").writeText("../../../../pool/slot-2/.git\n")
        relative.resolve(".git").writeText("gitdir: ../../repo/.git/worktrees/slot-2\n")
        relative.resolve("gradlew").writeText("")

        val worktree = worktrees.at(relative.resolve("app"))!!

        assertThat(worktree.repo.main).isEqualTo(main)
        assertThat(worktree.repo.checkouts()).containsExactly(main, linked, relative)
    }

    @Test
    fun `a checkout reached through a link is the worktree at its real path`() {
        val link = Files.createSymbolicLink(base.resolve("link"), main)

        val (worktree, relPath) = worktrees.find(link.resolve("app/src/A.kt"))!!

        assertThat(worktree.root).isEqualTo(main)
        assertThat(relPath).isEqualTo("app/src/A.kt")
        assertThat(worktrees.at(link.resolve("app"))).isSameInstanceAs(worktrees.at(main))
        assertThat(worktrees.repos().map { it.main }).containsExactly(main)
    }

    @Test
    fun `a link to a file, and what lies behind a link that leads out of the checkout, belong to no checkout`() {
        val outside = base.resolve("outside").createDirectories()
        outside.resolve("Elsewhere.kt").writeText("class Elsewhere\n")
        main.resolve("app/src").createDirectories()
        Files.createSymbolicLink(main.resolve("app/src/Linked.kt"), outside.resolve("Elsewhere.kt"))
        Files.createSymbolicLink(main.resolve("vendor"), outside)
        Files.createSymbolicLink(main.resolve("alias"), main.resolve("app"))

        assertThat(worktrees.find(main.resolve("app/src/Linked.kt"))).isNull()
        assertThat(worktrees.find(main.resolve("vendor/Elsewhere.kt"))).isNull()
        assertThat(worktrees.at(main.resolve("vendor"))).isNull()
        assertThat(worktrees.find(main.resolve("alias/src/A.kt"))!!.second).isEqualTo("app/src/A.kt")
    }

    @Test
    fun `a checkout without a Gradle wrapper holds nothing`() {
        val plain = base.resolve("plain")
        plain.resolve(".git").createDirectories()

        assertThat(worktrees.find(plain.resolve("src/A.kt"))).isNull()
        assertThat(worktrees.at(plain)).isNull()
    }

    @Test
    fun `a file outside every checkout or under a build directory belongs to none`() {
        assertThat(worktrees.find(base.resolve("loose/A.kt"))).isNull()
        assertThat(worktrees.find(main.resolve("app/build/generated/A.kt"))).isNull()
    }

    @Test
    fun `a checkout that is not a linked worktree is a repository of its own`() {
        val nested = main.resolve("vendor/library")
        nested.createDirectories()
        nested.resolve(".git").writeText("gitdir: ../../.git/modules/library\n")
        nested.resolve("gradlew").writeText("")

        val worktree = worktrees.at(nested.resolve("src"))!!

        assertThat(worktree.root).isEqualTo(nested)
        assertThat(worktree.repo.main).isEqualTo(nested)
    }

    @Test
    fun `a repository is known once something in it was asked about`() {
        assertThat(worktrees.repos()).isEmpty()

        worktrees.find(linked.resolve("app/src/A.kt"))

        assertThat(worktrees.repos().map { it.main }).containsExactly(main)
    }

    @Test
    fun `a command names the checkouts it mentions a path in`() {
        assertThat(named("cd $linked && python3 fix.py")).containsExactly(linked)
        assertThat(named("diff $main/a.kt '$linked/a.kt'")).containsExactly(main, linked).inOrder()
        assertThat(named("git --git-dir=$main/.git log -1; (cd $linked/app; ls)")).containsExactly(main, linked).inOrder()
    }

    @Test
    fun `a longer path that starts like a root names nothing`() {
        assertThat(named("ls $main-old ${linked}2/src")).isEmpty()
    }

    @Test
    fun `a command that mentions no checkout names nothing`() {
        assertThat(named("git status && ./gradlew detekt && cat app/src/A.kt > /dev/null")).isEmpty()
    }

    @Test
    fun `a command that names no checkout concerns the one it changes into, or else the one it runs in`() {
        assertThat(concerned("git status && ./gradlew detekt", linked.resolve("app"))).containsExactly(linked)
        assertThat(concerned("cd app && ./gradlew detekt", linked)).containsExactly(linked)
        assertThat(concerned("git fetch; cd '../../repo/app' && ./gradlew detekt", linked)).containsExactly(main)
    }

    @Test
    fun `a command that changes into a directory outside every checkout concerns none`() {
        assertThat(concerned("cd $base/elsewhere && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd .. && gradle build", linked)).isEmpty()
        assertThat(concerned("cd ~/no-such-checkout-${System.nanoTime()} && ./gradlew detekt", linked)).isEmpty()
    }

    @Test
    fun `a command that changes into a directory only the shell can resolve concerns none`() {
        assertThat(concerned("cd \"\$REPO/app\" && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd \$(git rev-parse --show-toplevel) && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd `pwd`/app && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd - && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd ~ && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("pushd app && ./gradlew detekt", linked)).isEmpty()
    }

    @Test
    fun `a command runs in the one checkout all of it is in`() {
        assertThat(ranIn("./gradlew detekt", linked.resolve("app"))).isEqualTo(linked)
        assertThat(ranIn("cd app && ./gradlew detekt\ncd ../lib && ./gradlew lint", linked)).isEqualTo(linked)
        assertThat(ranIn("cp $main/A.kt A.kt && ./gradlew detekt", linked)).isEqualTo(linked)
    }

    @Test
    fun `a command that is in two checkouts, outside every one, or where only the shell knows runs in none`() {
        assertThat(ranIn("cd $main && ./gradlew detekt; cd $linked && ./gradlew lint", linked)).isNull()
        assertThat(ranIn("cd .. && ./gradlew detekt", linked)).isNull()
        assertThat(ranIn("cd \"\$DIR\" && ./gradlew detekt | tee $linked/out.log", linked)).isNull()
        assertThat(ranIn("./gradlew detekt", base)).isNull()
    }
}
