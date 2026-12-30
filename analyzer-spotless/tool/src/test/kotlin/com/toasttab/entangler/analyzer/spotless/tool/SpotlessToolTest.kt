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

package com.toasttab.entangler.analyzer.spotless.tool

import com.diffplug.spotless.FormatterStep
import com.diffplug.spotless.Lint
import com.diffplug.spotless.generic.EndWithNewlineStep
import com.diffplug.spotless.generic.ReplaceRegexStep
import com.diffplug.spotless.generic.TrimTrailingWhitespaceStep
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.spotless.settings.FAILED
import com.toasttab.entangler.analyzer.spotless.settings.SpotlessSettings
import com.toasttab.entangler.analyzer.spotless.settings.UNCORRECTED
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.ObjectOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.writeText

private const val MARK = "/@entangler-checkout@"

private class Flagging : FormatterStep {
    override fun getName(): String =
        "flagging"

    override fun format(rawUnix: String, file: File): String? {
        val line = rawUnix.lines().indexOfFirst { it == "flagged" }
        if (line >= 0) {
            throw Lint.atLine(line + 1, "no-flag", "flagged\nhere").shortcut()
        }
        return null
    }

    override fun close() =
        Unit
}

private class Unflagging : FormatterStep {
    override fun getName(): String =
        "unflagging"

    override fun format(rawUnix: String, file: File): String =
        rawUnix.replace("flagged", "fine")

    override fun close() =
        Unit
}

private class Throwing : FormatterStep {
    override fun getName(): String =
        "throwing"

    override fun format(rawUnix: String, file: File): String =
        error("not source yet")

    override fun close() =
        Unit
}

/** Rewrites nothing and cannot say what it would report. */
private class Unreporting : FormatterStep {
    override fun getName(): String =
        "unreporting"

    override fun format(rawUnix: String, file: File): String? =
        null

    override fun lint(content: String, file: File): List<Lint> =
        error("cannot check")

    override fun close() =
        Unit
}

private class Heading(
    private val read: File
) : FormatterStep {
    override fun getName(): String =
        "heading"

    override fun format(rawUnix: String, file: File): String =
        read.readText() + rawUnix

    override fun close() =
        Unit
}

/** Returns the supplied file's content, regardless of the supplied content. */
private class Reading : FormatterStep {
    override fun getName(): String =
        "reading"

    override fun format(rawUnix: String, file: File): String =
        file.readText()

    override fun close() =
        Unit
}

/** Prepends the supplied file's path to the content. */
private class Naming : FormatterStep {
    override fun getName(): String =
        "naming"

    override fun format(rawUnix: String, file: File): String =
        "${file.path}\n$rawUnix"

    override fun close() =
        Unit
}

/** Prepends the content of [read] from the step's first run. */
private class Remembering(
    private val read: File
) : FormatterStep {
    private var held: String? = null

    override fun getName(): String =
        "remembering"

    override fun format(rawUnix: String, file: File): String =
        (held ?: read.readText().also { held = it }) + rawUnix

    override fun close() =
        Unit
}

private val closed = ConcurrentHashMap.newKeySet<String>()

/** Records closure under [named], unless [fails] makes closing throw. */
private class Closing(
    private val named: String,
    private val fails: Boolean
) : FormatterStep {
    override fun getName(): String =
        named

    override fun format(rawUnix: String, file: File): String? =
        null

    override fun close() {
        closed += named
        if (fails) {
            throw IOException("cannot close")
        }
    }
}

/** Simulates a Spotless version without the lint API. */
private class Outdated : FormatterStep {
    override fun getName(): String =
        "outdated"

    override fun format(rawUnix: String, file: File): String =
        rawUnix.trimEnd() + "\n"

    override fun lint(content: String, file: File): List<Lint> =
        throw NoSuchMethodError("FormatterStep.lint")

    override fun close() =
        Unit
}

/** What a step reports with in a Spotless whose way of carrying what is reported does not link here. */
private class Unlinked :
    RuntimeException("reports in a way that does not link"),
    Lint.Has {
    override fun getLints(): List<Lint> =
        throw NoSuchMethodError("Lint.Has.getLints")
}

/** Reports by throwing what cannot say what it carries. */
private class Misreporting : FormatterStep {
    override fun getName(): String =
        "misreporting"

    override fun format(rawUnix: String, file: File): String =
        throw Unlinked()

    override fun close() =
        Unit
}

/** Holds a primitive type, which no class loader finds by its name, and puts that name in front of the content. */
private class Typed : FormatterStep {
    private val type: Class<*> = Int::class.java

    override fun getName(): String =
        "typed"

    override fun format(rawUnix: String, file: File): String =
        "${type.name} $rawUnix"

    override fun close() =
        Unit
}

/** Fails as a virtual machine that has run out of memory does. */
private class Exhausting : FormatterStep {
    override fun getName(): String =
        "exhausting"

    override fun format(rawUnix: String, file: File): String =
        throw OutOfMemoryError("no memory left")

    override fun close() =
        Unit
}

private const val FILE = "/checkout/src/A.kt"

private fun step(made: FormatterStep, local: Map<String, String> = emptyMap(), file: String? = null): SpotlessSettings.Step {
    val bytes = ByteArrayOutputStream()
    ObjectOutputStream(bytes).use { it.writeObject(made) }
    return SpotlessSettings.Step(made.name, made.name, bytes.toByteArray(), local, file)
}

private fun request(content: String, steps: List<SpotlessSettings.Step>, root: Path, ending: String, configs: Map<String, String> = emptyMap()) =
    ToolRequest("$root/src/A.kt", content, root.toString(), "", 0, SpotlessSettings(ending, steps, configs))

private fun ask(content: String, steps: List<SpotlessSettings.Step>, root: Path = Path.of("/checkout"), ending: String = "\n"): ToolReply =
    SpotlessTool().analyze(request(content, steps, root, ending))

private val ToolReply.lints: List<ToolFinding>
    get() = findings.filter { it.severity == UNCORRECTED }

private val ToolReply.failed: List<ToolFinding>
    get() = findings.filter { it.severity == FAILED }

class SpotlessToolTest {
    @Test
    fun `each step works on what the one before it left, and the ones that rewrote the content are named`() {
        val reply = ask("one  \ntwo", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertThat(reply.rewrite!!.content).isEqualTo("one\ntwo\n")
        assertThat(reply.rewrite!!.by).containsExactly("trimTrailingWhitespace", "endWithNewline").inOrder()
        assertThat(reply.lints).isEmpty()
        assertThat(reply.failed).isEmpty()
    }

    @Test
    fun `content the steps leave alone comes back as it was`() {
        val reply = ask("one\n", listOf(step(TrimTrailingWhitespaceStep.create()), step(EndWithNewlineStep.create())))

        assertThat(reply.rewrite!!.content).isEqualTo("one\n")
        assertThat(reply.rewrite!!.by).isEmpty()
    }

    @Test
    fun `the content comes back with the line ending the format leaves`() {
        val reply = ask("one\r\ntwo  \r\n", listOf(step(TrimTrailingWhitespaceStep.create())), ending = "\r\n")

        assertThat(reply.rewrite!!.content).isEqualTo("one\r\ntwo\r\n")
        assertThat(ask("one\r\ntwo\r\n", listOf(step(TrimTrailingWhitespaceStep.create()))).rewrite!!.content).isEqualTo("one\ntwo\n")
    }

    @Test
    fun `what a step reports without rewriting is told with its line and code`() {
        val reply = ask("fine\nTODO later\n", listOf(step(ReplaceRegexStep.lint("no-todo", "TODO", "finish it"))))

        assertThat(reply.lints).containsExactly(ToolFinding("TODO", "finish it", FILE, 2, 0, UNCORRECTED))
        assertThat(reply.rewrite!!.content).isEqualTo("fine\nTODO later\n")
    }

    @Test
    fun `what a step reports by throwing is placed where the later steps left the line`() {
        val root = Files.createTempDirectory("tool").toRealPath()
        root.resolve("header.txt").writeText("// header\n")
        val heading = step(Heading(File("$MARK/header.txt")))

        val alone = ask("fine\nflagged\n", listOf(step(Flagging())), root)
        val moved = ask("fine\nflagged\n", listOf(step(Flagging()), heading), root)

        assertThat(alone.lints).containsExactly(ToolFinding("no-flag", "flagged here", "$root/src/A.kt", 2, 0, UNCORRECTED))
        assertThat(moved.lints).containsExactly(ToolFinding("no-flag", "flagged here", "$root/src/A.kt", 3, 0, UNCORRECTED))
        assertThat(moved.rewrite!!.content).isEqualTo("// header\nfine\nflagged\n")
    }

    @Test
    fun `what a step reported by throwing is not told once a later step has rewritten what it reported`() {
        val reply = ask("flagged\n", listOf(step(Flagging()), step(Unflagging())))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.TOLD)
        assertThat(reply.findings).isEmpty()
        assertThat(reply.rewrite!!.content).isEqualTo("fine\n")
    }

    @Test
    fun `a step that throws anything else is told as unable to work on the content`() {
        val reply = ask("fine\n", listOf(step(Throwing()), step(EndWithNewlineStep.create())))

        assertThat(reply.failed).containsExactly(ToolFinding("throwing", "java.lang.IllegalStateException: not source yet", FILE, 0, 0, FAILED))
        assertThat(reply.outcome).isEqualTo(ToolOutcome.UNSURE)
        assertThat(reply.lints).isEmpty()
    }

    @Test
    fun `a step that cannot say what it reports is told as unable to work on the content`() {
        val reply = ask("fine\n", listOf(step(Unreporting())))

        assertThat(reply.failed).containsExactly(ToolFinding("unreporting", "java.lang.IllegalStateException: cannot check", FILE, 0, 0, FAILED))
        assertThat(reply.lints).isEmpty()
    }

    @Test
    fun `a file the sync wrote under the mark is read from the checkout, or from where the request says`() {
        val root = Files.createTempDirectory("tool").toRealPath()
        root.resolve("header.txt").writeText("// in the checkout\n")
        val elsewhere = Files.createTempFile("header", ".txt").also { it.writeText("// elsewhere\n") }
        val heading = Heading(File("$MARK/header.txt"))

        val redirected = ask("fine\n", listOf(step(heading, mapOf("header.txt" to elsewhere.toString()))), root)

        assertThat(ask("fine\n", listOf(step(heading)), root).rewrite!!.content).isEqualTo("// in the checkout\nfine\n")
        assertThat(redirected.rewrite!!.content).isEqualTo("// elsewhere\nfine\n")
    }

    @Test
    fun `a step is read again once a settings file holds something else, and is kept until then`() {
        val root = Files.createTempDirectory("tool").toRealPath()
        val header = root.resolve("header.txt")
        val steps = listOf(step(Remembering(File("$MARK/header.txt"))))
        val tool = SpotlessTool()

        fun ask(holds: String): String =
            tool.analyze(request("fine\n", steps, root, "\n", mapOf("$root/settings" to holds))).rewrite!!.content

        header.writeText("// one\n")
        val first = ask("one")
        header.writeText("// two\n")
        val kept = ask("one")
        val again = ask("two")

        assertThat(first).isEqualTo("// one\nfine\n")
        assertThat(kept).isEqualTo("// one\nfine\n")
        assertThat(again).isEqualTo("// two\nfine\n")
    }

    @Test
    fun `a step that cannot be read is the whole reply`() {
        val unread = SpotlessSettings.Step("ktlint", "ktlint", ByteArray(4), emptyMap(), null)

        val reply = ask("fine\n", listOf(unread))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.UNABLE)
        assertThat(reply.note).startsWith("ktlint: ")
        assertThat(reply.rewrite).isNull()
    }

    @Test
    fun `a step with a file of its own is handed that file, and the steps beside it the file's real path`() {
        val copy = Files.createTempFile("copy", ".txt")
        copy.writeText("what the copy holds\n")

        val reply = ask("the content\n", listOf(step(Reading(), file = copy.toString()), step(Naming())))

        assertThat(reply.rewrite!!.content).isEqualTo("/checkout/src/A.kt\nwhat the copy holds\n")
        assertThat(reply.rewrite!!.by).containsExactly("reading", "naming").inOrder()
    }

    @Test
    fun `closing the tool half closes every step it kept, one that fails to close included`() {
        val tool = SpotlessTool()
        val steps = listOf(step(Closing("closing one", fails = true)), step(Closing("closing two", fails = false)))
        tool.analyze(request("fine\n", steps, Path.of("/checkout"), "\n"))
        val before = closed.filter { it.startsWith("closing ") }

        tool.close()

        assertThat(before).isEmpty()
        assertThat(closed).containsAtLeast("closing one", "closing two")
    }

    @Test
    fun `the steps kept for other formats are let go once there are as many as are kept`() {
        val tool = SpotlessTool()

        fun ask(index: Int) {
            tool.analyze(request("fine\n", listOf(step(Closing("kept $index", fails = false))), Path.of("/checkout"), "\n"))
        }
        repeat(64, ::ask)
        val within = closed.count { it.startsWith("kept ") }

        ask(64)

        assertThat(within).isEqualTo(0)
        assertThat(closed.count { it.startsWith("kept ") }).isEqualTo(64)
        assertThat(closed).doesNotContain("kept 64")
    }

    @Test
    fun `a step of a Spotless too old to say what it reports rewrites the content and reports nothing`() {
        val reply = ask("fine  \n", listOf(step(Outdated())))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.TOLD)
        assertThat(reply.rewrite!!.content).isEqualTo("fine\n")
        assertThat(reply.findings).isEmpty()
    }

    @Test
    fun `a step that reports by throwing what does not link here is told as unable to work on the content`() {
        val reply = ask("fine\n", listOf(step(Misreporting())))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.UNSURE)
        assertThat(reply.failed.map { it.rule to it.message.substringAfter(": ") })
            .containsExactly("misreporting" to "reports in a way that does not link")
        assertThat(reply.lints).isEmpty()
    }

    @Test
    fun `a step that holds a primitive type is read with it`() {
        val reply = ask("fine\n", listOf(step(Typed())))

        assertThat(reply.outcome).isEqualTo(ToolOutcome.TOLD)
        assertThat(reply.rewrite!!.content).isEqualTo("int fine\n")
    }

    @Test
    fun `a virtual machine out of memory in a step is the request's failure, and not told as the step's`() {
        val failure = assertThrows<OutOfMemoryError> { ask("fine\n", listOf(step(Exhausting()))) }

        assertThat(failure).hasMessageThat().isEqualTo("no memory left")
    }

    @Test
    fun `no environment is kept by name, so there is none to count, trim or release`() {
        val tool = SpotlessTool()
        tool.analyze(request("fine\n", listOf(step(EndWithNewlineStep.create())), Path.of("/checkout"), "\n"))

        assertThat(tool.count()).isEqualTo(0)
        assertThat(tool.trim(Duration.ZERO)).isEqualTo(0)
        assertThat(tool.release(listOf(""))).isEqualTo(0)
    }
}
