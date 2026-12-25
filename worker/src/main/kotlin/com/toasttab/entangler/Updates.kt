package com.toasttab.entangler

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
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
            SHORT
        )}) differs from this installation (${installed.take(SHORT)}). To update, run: $launcher update"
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
            return
        }
    }
}

/** The commit `main` is at on the `origin` of the git checkout at [checkout], or null when git cannot say within ten seconds. */
internal fun mainCommit(checkout: Path): String? =
    runCatching {
        val ssh = System.getenv("GIT_SSH_COMMAND") ?: git(checkout, emptyMap(), "config", "--get", "core.sshCommand") ?: "ssh"
        val quiet = mapOf(
            "GIT_TERMINAL_PROMPT" to "0",
            "GIT_ASKPASS" to "true",
            "SSH_ASKPASS_REQUIRE" to "never",
            "GIT_SSH_COMMAND" to "$ssh -o BatchMode=yes"
        )
        git(checkout, quiet, "ls-remote", "origin", "refs/heads/main")?.substringBefore('\t')
    }.getOrNull()

/** The output of a git command that prints a line or two, or null when it fails or takes over ten seconds. */
private fun git(checkout: Path, environment: Map<String, String>, vararg arguments: String): String? {
    val builder =
        ProcessBuilder(listOf("git", "-C", checkout.toString()) + arguments)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .redirectInput(ProcessBuilder.Redirect.from(NOTHING))
    builder.environment() += environment
    val process = builder.start()
    if (!process.waitFor(LOOKUP_LIMIT.toSeconds(), TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return null
    }
    return process.inputStream.readAllBytes().toString(Charsets.UTF_8).trim().takeIf { process.exitValue() == 0 && it.isNotEmpty() }
}

private val COMMIT = Regex("[a-f0-9]{40}")
private val NOTHING = Path.of("/dev/null").toFile()
private val REFRESH = Duration.ofHours(1)
private val LOOKUP_LIMIT = Duration.ofSeconds(10)
private const val SHORT = 7
