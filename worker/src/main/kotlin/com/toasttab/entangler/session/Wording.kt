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

package com.toasttab.entangler.session

import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.workspace.Wirings
import java.nio.file.Path

/** A finding as an agent is told it: under [relPath], with [file] as the path a command takes. */
internal data class Told(
    val relPath: String,
    val file: Path,
    val finding: Finding
)

/**
 * What an agent is told, word for word.
 *
 * @param launcher the command that checks and formats files, which the advice names
 */
internal class Wording(
    launcher: Path
) {
    private val command = word(launcher.toString())

    /** The problems a session's changes introduced, told with a later tool call. [later] more go out with later replies. */
    fun introduced(findings: List<Told>, later: Int): String =
        render("This repository's static analysis reports problems your changes introduced. Fix them now.", findings, later)

    /**
     * That [files] still hold problems a session's changes introduced when it wants to finish, with the command that prints them.
     * A file under [cwd], the directory the session runs in, is named from there. Past [MAX_NAMED] files the command is given
     * [checkouts], the checkouts the files are in, which checks what their branches change.
     */
    fun remaining(files: List<Path>, checkouts: List<Path>, cwd: Path?): String {
        val have = if (files.size == 1) "1 file has" else "${files.size} files have"
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val checked = if (more > 0) checkouts else files
        val among = if (more > 0) " (${files.take(MAX_NAMED).joinToString(" ") { named(it, within) }} and $more more)" else ""
        return "entangler: $have static-analysis findings from this session$among. Run $command check " +
            "${checked.joinToString(" ") { named(it, within) }} and fix what it prints. ${gate("format")}"
    }

    /** [path] as a word of a shell command run in [within], from which a path under it is named. */
    private fun named(path: Path, within: Path?): String =
        word((if (within != null && path.startsWith(within)) within.relativize(path) else path).toString().ifEmpty { "." })

    /** What the analyzers behind the Gradle [tasks] a command asks for find in what the branch changes, and how many [later] findings there are. */
    fun found(tasks: List<String>, findings: List<Told>, later: Int): String =
        render(
            "entangler: the analyzers behind ${tasks.joinToString(", ")} report these problems in the source files this branch changes. " +
                "The tasks in that command may cover only some of these files:",
            findings,
            later
        )

    /**
     * The message that the findings of the Gradle [tasks] a command asks for are unknown until a sync ends, with how long that
     * sync has run, how long the last one took, and the command that waits for it and then checks what the branch changes in
     * [checkout].
     */
    fun syncing(tasks: List<String>, syncing: Wirings.Syncing, checkout: Path): String {
        val usual = syncing.usual?.let { "That took ${it.toSeconds()} s the last time and has" } ?: "It has"
        return "entangler: a build file changed, and Gradle is being asked how the build is set up now. Until it answers, nothing can " +
            "be said of what ${tasks.joinToString(", ")} would find. $usual run for ${syncing.elapsed.toSeconds()} s. This waits for it " +
            "and then says in seconds what those tasks would find in the source files this branch changes: $command check ${word(
                checkout.toString()
            )}\n"
    }

    /**
     * The message that whether [files] compile with the build's current setup is unknown until a sync ends, with how long that
     * sync has run, how long the last one took, and the command that waits for it and then checks them. A turn that is
     * [finishing] is told to run it.
     * A file under [cwd], the directory the session runs in, is named from there. Past [MAX_NAMED] files the command is given
     * [checkouts], the checkouts the files are in.
     */
    fun awaiting(files: List<Path>, checkouts: List<Path>, syncing: Wirings.Syncing, cwd: Path?, finishing: Boolean): String {
        val usual = syncing.usual?.let { "That took ${it.toSeconds()} s the last time and has" } ?: "It has"
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) }
        val them = if (files.size == 1) "$named compiles" else "$named${if (more > 0) " and $more more" else ""} compile"
        val checked = if (more > 0) checkouts.joinToString(" ") { named(it, within) } else named
        val next =
            if (finishing) {
                "Before you finish, run this, which waits for it and then prints what the analyzers find:"
            } else {
                "What is found then reaches you with a later tool call or before you finish. This waits for it and then prints it:"
            }
        return "entangler: a build file changed, and Gradle is being asked how the build is set up now. Until it answers, it cannot be " +
            "said whether $them for every variant the build has. $usual run for ${syncing.elapsed.toSeconds()} s. $next " +
            "$command check $checked\n${gate("format")}\n"
    }

    /**
     * That a build was rewriting the classes [files] compile against while the analyzers ran, told to a session that wants to
     * finish. A file under [cwd], the directory the session runs in, is named from there.
     */
    fun rebuilding(files: List<Path>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) }
        val them = if (files.size == 1) "$named compiles" else "$named${if (more > 0) " and $more more" else ""} compile"
        return "entangler: a build was rewriting the classes $them against while the analyzers ran, so what they find is not " +
            "known yet. Do not run their Gradle tasks for this. Once the build has ended, run $command check $named\n"
    }

    /**
     * That analyzers could not say what is in [files] of a session that wants to finish, with what the first of them [said] went
     * wrong and the Gradle [tasks] that run those analyzers. A file under [cwd], the directory the session runs in, is named
     * from there.
     */
    fun unanalyzed(files: List<Path>, said: String, tasks: List<String>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) } + if (more > 0) " and $more more" else ""
        val reason = if (said.isEmpty()) "" else ": ${said.trimEnd('.')}"
        val run = if (tasks.isEmpty()) "Their Gradle tasks check it." else "These Gradle tasks check it: ${tasks.joinToString(", ")}."
        return "entangler: static analysis could not be completed here for $named$reason. When that is not an error in the " +
            "change, the classes it names have not been built here, and what the analyzers would find is not known. $run\n"
    }

    /**
     * That [files] use the classes of the source sets [unbuilt], which no worktree has built, so that the analyzers that
     * resolve types cannot check them, with the Gradle tasks that build those classes and that the files are checked again once
     * they are built. Told when an edit is found to. A file under [cwd], the directory the session runs in, is named from there.
     */
    fun unbuilt(files: List<Path>, unbuilt: List<Unbuilt>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) } + if (more > 0) " and $more more" else ""
        val tasks = unbuilt.mapNotNull { it.builder }.distinct()
        val build =
            when (tasks.size) {
                0 -> "Compile them with Gradle first."
                1 -> "This Gradle task builds them: ${tasks.single()}."
                else -> "These Gradle tasks build them: ${tasks.joinToString(", ")}."
            }
        val checked = "${if (files.size == 1) "The file is" else "The files are"} checked again here once they are built."
        val lacking = unbuilt.joinToString(", ") { it.named }
        return "entangler: $named ${if (files.size == 1) "uses" else "use"} classes that no worktree of this repository has built: " +
            "$lacking. The analyzers that resolve types cannot check ${if (files.size == 1) "it" else "them"} " +
            "until those are built, and the unresolved references may not be errors in your change. $build $checked\n"
    }

    /** That Gradle could not read the build as the checkout has it, with what Gradle [said] went wrong. */
    fun unconfigured(said: String): String =
        "entangler: Gradle cannot configure this build as the checkout is now, so no Gradle task will run and the analyzers here read " +
            "the build as it was before. Gradle says:\n$said\n"

    /** That the Gradle [tasks] a command asks for repeat analyzers that found nothing in the [files] source files the branch changes. */
    fun notNeeded(tasks: List<String>, files: Int): String {
        val changed = if (files == 1) "1 source file" else "$files source files"
        val repeats = if (tasks.size == 1) "repeats" else "repeat"
        val them = if (tasks.size == 1) "it" else "them"
        return "entangler: ${tasks.joinToString(", ")} in that command $repeats analyzers that had already checked the $changed this branch " +
            "changes and found no problems. Leave $them out of later commands. To check for yourself, in seconds: " +
            "$command check <file or directory>... ${gate("format")}\n"
    }

    /**
     * What an agent is told when its session starts in a repository whose builds have Gradle [tasks] the analyzers repeat, or null
     * without any.
     *
     * @param also what the analyzers behind them say they report besides
     * @param exceptions what the analyzers behind them say they leave to their tasks
     */
    fun standing(tasks: List<String>, also: List<String>, exceptions: List<String>): String? {
        if (tasks.isEmpty()) {
            return null
        }
        val more = also.joinToString("") { " $it" }
        val exception = exceptions.joinToString("") { " One exception: $it" }
        return "entangler: static analysis runs here as you work. The analyzers behind the Gradle tasks " +
            "${tasks.joinToString(", ")} check each source file you change, by an edit or through the shell. Their findings on your " +
            "changes reach you with a later tool call, and anything left is reported before you finish. Do not run those tasks through " +
            "Gradle, not even as a last check of your work, nor an umbrella task that includes them, such as check or build: they repeat " +
            "the same analyzers and take minutes. Run the tasks you do need, such as the tests, by name.$more$exception To verify your " +
            "work, in seconds: $command check <file or directory>... ${gate("$command format")}\n"
    }

    /**
     * What the check command makes of a directory and how it ends, for the messages that name it, with [format] as what they
     * call the command that formats.
     */
    private fun gate(format: String): String =
        "check . at the checkout's root checks every source file the branch changes, and check <directory> those under it. " +
            "It exits non-zero when something is wrong, and $format takes the same arguments."

    /**
     * [header], then [findings] by file, how many [more] there are, and the command that formats the files a formatter would
     * rewrite, to be run in place of editing them: a finding shows only the first line the formatter would change.
     */
    private fun render(header: String, findings: List<Told>, more: Int): String =
        buildString {
            append(header).append('\n')
            findings.groupBy({ it.relPath }, { it.finding }).forEach { (path, list) ->
                append(path).append('\n')
                list.forEach { append("  ${it.line}:${it.column} ${it.analyzer} ${it.rule}: ${it.message.take(MAX_MESSAGE)}\n") }
            }
            if (more > 0) {
                append("and $more more\n")
            }
            val unformatted = findings.filter { it.finding.rule == UNFORMATTED }.map { it.file }.distinct()
            if (unformatted.isNotEmpty()) {
                append("A formatter changes more than the line shown. Run this command and do not format by hand.\n")
                append("To format: $command format ${unformatted.joinToString(" ") { word(it.toString()) }}\n")
            }
        }
}

/** How many findings one reply holds. */
internal const val MAX_TOLD = 15

/** How many files a held turn is told by name. */
internal const val MAX_NAMED = 5
private const val MAX_MESSAGE = 300
private val PLAIN_WORD = Regex("""[\w@%+=:,./-]+""")

/** [text] as one word of a shell command: as it is when a shell reads it as one, and in single quotes when not. */
private fun word(text: String): String =
    if (PLAIN_WORD.matches(text)) text else "'${text.replace("'", "'\\''")}'"
