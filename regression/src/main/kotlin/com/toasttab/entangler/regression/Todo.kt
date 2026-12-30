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

package com.toasttab.entangler.regression

import com.toasttab.entangler.client.GRADLE
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.orFail
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.client.remade
import com.toasttab.entangler.client.run
import com.toasttab.entangler.client.todoRepository
import com.toasttab.entangler.client.todoSdk
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.writeText

/**
 * Where the commands run: the [installation] they run against, and the [environment] and [home] directory of whoever runs them,
 * which say where the Android SDK and the harnesses' settings are.
 */
internal class Site(
    val installation: Installation,
    val environment: Map<String, String>,
    val home: String,
)

/** The to-do app the commands run against: the repository made from it under the [site]'s installation and that repository's second worktree. */
internal class Todo(
    private val site: Site
) {
    val fixture: Path = site.installation.home.resolve("regression/todo")
    val checkouts: Path = site.installation.home.resolve("var/regression")
    val main: Path = checkouts.resolve("todo")
    val worktree: Path = checkouts.resolve("todo-work")

    /**
     * Makes a repository of the to-do app with a second worktree, builds that worktree and syncs it.
     * Returns the worktree's real path. Ends the program when there is no Android SDK or the app does not build.
     */
    fun prepare(): Path {
        val sdk = todoSdk(site.environment, site.home)
        remade(fixture, checkouts.resolve("fixture.sha256"), main.resolve(".git")) {
            deleteTree(checkouts)
            todoRepository(fixture, main, sdk, ::git)
            git(listOf("worktree", "add", "--quiet", "-b", "regression", worktree.toString()))
        }
        listOf(main, worktree).forEach { it.resolve("local.properties").writeText("sdk.dir=$sdk\n") }
        val built = run(GRADLE + BUILT, worktree, environment = site.environment)
        if (built.status != 0) {
            throw refusal("the to-do app did not build:\n" + (built.output + built.errors).takeLast(BUILD_OUTPUT_KEPT))
        }
        val sync = listOf(site.installation.launcher.toString(), "sync", worktree.toString())
        run(sync, environment = site.environment).orFail(sync)
        return worktree.toRealPath()
    }

    private fun git(words: List<String>) {
        val command = listOf("git", "-C", main.toString(), "-c", "user.name=entangler", "-c", "user.email=entangler@example.com") + words
        run(command, environment = site.environment).orFail(command)
    }

    /** Ends the program unless [worktree] has no changes and no scratch file, so that the scratch file is all its branch changes. */
    fun refuseChanged(worktree: Path) {
        val status = listOf("git", "-C", worktree.toString(), "status", "--porcelain")
        val changed = run(status).orFail(status).trim()
        if (changed.isNotEmpty()) {
            throw refusal("$worktree has changes of its own. Use a worktree with none:\n" + changed.take(CHANGES_SHOWN))
        }
        if (worktree.resolve(Scratch.RELATIVE).exists()) {
            throw refusal("${Scratch.RELATIVE} exists already")
        }
    }
}

/** What a command works with: the [worker], the to-do app's repository and its prepared [worktree], and where it says what held. */
internal class Prepared(
    val site: Site,
    val worker: Worker,
    val todo: Todo,
    val worktree: Path,
    val checks: Checks,
)

/**
 * Prepares the to-do app's worktree at [site] and does [work] in it, then deletes the [scratch] files, which are named from the worktree,
 * whether or not the work ended well. The worker is started first, and when [telling] the program ends unless it tells agents
 * what it finds. Ends the program, deleting nothing, when the worktree has changes or a scratch file of its own. Returns the
 * exit status for what held.
 */
internal fun withTodo(site: Site, telling: Boolean, scratch: List<String>, work: (Prepared) -> Unit): Int {
    val worker = Worker(site.installation)
    val todo = Todo(site)
    val worktree = todo.prepare()
    if (telling) {
        worker.requireTelling()
    } else {
        worker.start()
    }
    todo.refuseChanged(worktree)
    val checks = Checks(::println)
    try {
        work(Prepared(site, worker, todo, worktree, checks))
    } finally {
        scratch.forEach { worktree.resolve(it).deleteIfExists() }
    }
    return checks.finish()
}

private val BUILT = listOf(":app:compileDebugKotlin", ":app:lintDebug", ":labels:compileKotlin", "--rerun")
private const val BUILD_OUTPUT_KEPT = 2000
private const val CHANGES_SHOWN = 400
