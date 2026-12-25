package com.toasttab.entangler.session

import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.UNFORMATTED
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

    /** The problems a session's changes introduced, told with a later tool call. */
    fun introduced(findings: List<Told>): String =
        render("This repository's static analysis reports problems your changes introduced. Fix them now.", findings)

    /** The problems a session's changes introduced that are still there when it wants to finish. */
    fun remaining(findings: List<Told>): String =
        render("This repository's static analysis still reports problems your changes introduced. Fix them before finishing.", findings)

    /** What the analyzers behind the Gradle [tasks] a command asks for find in what the branch changes. */
    fun found(tasks: List<String>, findings: List<Told>): String =
        render(
            "entangler: the analyzers behind ${tasks.joinToString(", ")} report these problems in the source files this branch changes. " +
                "The tasks in that command may cover only some of these files:",
            findings
        )

    /** That the Gradle [tasks] a command asks for repeat analyzers that found nothing in the [files] source files the branch changes. */
    fun notNeeded(tasks: List<String>, files: Int): String {
        val changed = if (files == 1) "1 source file" else "$files source files"
        val repeats = if (tasks.size == 1) "repeats" else "repeat"
        val them = if (tasks.size == 1) "it" else "them"
        return "entangler: ${tasks.joinToString(", ")} in that command $repeats analyzers that had already checked the $changed this branch " +
            "changes and found no problems. Leave $them out of later commands. To see for yourself what the analyzers find in a file, in " +
            "seconds: $command check <file>...\n"
    }

    /** What an agent is told when its session starts in a repository whose builds have Gradle [tasks] the analyzers repeat, or null without any. */
    fun standing(tasks: List<String>): String? {
        if (tasks.isEmpty()) {
            return null
        }
        return "entangler: this repository's static analysis runs here as you work. The analyzers behind the Gradle tasks " +
            "${tasks.joinToString(", ")} check each source file you change, by an edit or through the shell. Their findings on your " +
            "changes reach you with a later tool call, and anything left is reported before you finish. Do not run those tasks through " +
            "Gradle to validate your changes: they repeat the same analyzers and take minutes. The same goes for an umbrella task that " +
            "includes them, such as check or build: run the tasks you do need, such as the tests, by name. To verify files yourself, run " +
            "$command check <file>... which prints what each analyzer finds, in seconds. To format a file as the repository's formatter " +
            "would: $command format <file>\n"
    }

    /** [header], then the first of [findings] by file, how many more there are, and the command that formats the files a formatter would rewrite. */
    private fun render(header: String, findings: List<Told>): String =
        buildString {
            append(header).append('\n')
            findings.take(MAX_FINDINGS).groupBy({ it.relPath }, { it.finding }).forEach { (path, list) ->
                append(path).append('\n')
                list.forEach { append("  ${it.line}:${it.column} ${it.analyzer} ${it.rule}: ${it.message.take(MAX_MESSAGE)}\n") }
            }
            if (findings.size > MAX_FINDINGS) {
                append("and ${findings.size - MAX_FINDINGS} more\n")
            }
            val unformatted = findings.filter { it.finding.rule == UNFORMATTED }.map { it.file }.distinct()
            if (unformatted.isNotEmpty()) {
                append("To format: $command format ${unformatted.joinToString(" ") { word(it.toString()) }}\n")
            }
        }
}

private const val MAX_FINDINGS = 15
private const val MAX_MESSAGE = 300
private val PLAIN_WORD = Regex("""[\w@%+=:,./-]+""")

/** [text] as one word of a shell command: as it is when a shell reads it as one, and in single quotes when not. */
private fun word(text: String): String =
    if (PLAIN_WORD.matches(text)) text else "'${text.replace("'", "'\\''")}'"
