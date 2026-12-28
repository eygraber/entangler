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

import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.workspace.git
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Tells people when the repository this installation was built from has a different commit on `main`.
 *
 * `main` is looked up at most once an hour, and at once after the installed build changes. A lookup that fails keeps what the
 * last one found, so an unreachable repository is silent. A different commit counts even when this installation is ahead of
 * `main` or has diverged from it. Without a commit recorded at build time nothing is looked up.
 *
 * @param stamp the commit the running build was made from, as the build recorded it, or null when it recorded none
 * @param cache where the last lookup is kept between worker runs
 * @param launcher the command whose `update` brings this installation up to date
 * @param lookup the commit `main` is at now, or null when that cannot be found out
 */
internal class Updates(
    stamp: String?,
    private val cache: Path,
    private val launcher: Path,
    private val clock: InstantSource,
    private val lookup: () -> String?
) {
    private class Known(
        val latest: String?,
        val checkedAt: Instant
    )

    val installed: String? = stamp?.trim()?.takeIf(COMMIT::matches)

    @Volatile
    private var known = read()
    private val checking = AtomicBoolean()
    private val told = ConcurrentHashMap.newKeySet<String>()

    /** Looks `main` up when the last lookup is an hour old. Returns at once while another call is looking. */
    fun refresh() {
        if (installed == null || Duration.between(known.checkedAt, clock.instant()) < REFRESH || !checking.compareAndSet(false, true)) {
            return
        }
        try {
            val latest = runCatching(lookup).getOrNull()?.trim()?.takeIf(COMMIT::matches) ?: known.latest
            if (latest != known.latest) {
                told.clear()
            }
            known = Known(latest, clock.instant())
            write()
        } finally {
            checking.set(false)
        }
    }

    /** One line saying that `main` differs from this installation and how to update, or null when it does not or that is not known. */
    fun difference(): String? {
        val latest = known.latest
        if (installed == null || latest == null || latest == installed) {
            return null
        }
        return "entangler on main (${latest.take(
            SHORT_COMMIT
        )}) differs from this installation (${installed.take(SHORT_COMMIT)}). To update, run: $launcher update"
    }

    /** [difference], the first time it is asked for [session] and null after that. */
    fun tell(session: String): String? =
        difference()?.takeIf { told.add(session) }

    private fun read(): Known {
        val saved = cache.takeIf { it.exists() }?.let { runCatching { parseObject(it.readText()) }.getOrNull() }
        if (installed == null || saved?.str("installed") != installed) {
            return Known(null, Instant.EPOCH)
        }
        return Known(saved.str("latest")?.takeIf(COMMIT::matches), Instant.ofEpochMilli(saved.str("checkedAt")?.toLongOrNull() ?: 0))
    }

    private fun write() {
        try {
            cache.parent.createDirectories()
            cache.writeText(
                buildJsonObject {
                    put("installed", installed)
                    put("latest", known.latest)
                    put("checkedAt", known.checkedAt.toEpochMilli())
                }.toString() + "\n"
            )
        } catch (_: IOException) {
        }
    }
}

/** The commit `main` is at on the `origin` of the git checkout at [checkout], or null when git cannot say within ten seconds. */
internal fun mainCommit(checkout: Path): String? =
    runCatching {
        val ssh = System.getenv("GIT_SSH_COMMAND") ?: git(checkout, listOf("config", "--get", "core.sshCommand"))?.trim() ?: "ssh"
        val quiet = mapOf(
            "GIT_TERMINAL_PROMPT" to "0",
            "GIT_ASKPASS" to "true",
            "SSH_ASKPASS_REQUIRE" to "never",
            "GIT_SSH_COMMAND" to "$ssh -o BatchMode=yes"
        )
        git(checkout, listOf("ls-remote", "origin", "refs/heads/main"), quiet)?.substringBefore('\t')
    }.getOrNull()

private val COMMIT = Regex("[a-f0-9]{40}")
private val REFRESH = Duration.ofHours(1)

/** How much of a commit's name is shown. */
internal const val SHORT_COMMIT = 7
