package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI
import java.nio.file.Path

class ClientTest {
    @Test
    fun `a reply's analyses carry their outcome, findings and times in ms`() {
        val analyses =
            analysesOf(
                reply(analysis("lint", "SKIPPED", cached = true, found = """[{"rule": "NewApi"}]""", note = "no model"), analysis("detekt"))
            )

        assertThat(analyses.map { it.analyzer }).containsExactly("lint", "detekt").inOrder()
        assertThat(analyses[0].outcome).isEqualTo("SKIPPED")
        assertThat(analyses[0].cached).isTrue()
        assertThat(analyses[0].inside).isEqualTo(2.0)
        assertThat(analyses[0].total).isEqualTo(3.0)
        assertThat(analyses[0].found).hasSize(1)
        assertThat(analyses[0].note).isEqualTo("no model")
        assertThat(analyses[1]).isEqualTo(Analysis("detekt", "OK", false, 3.0, 2.0, emptyList(), null))
    }

    @Test
    fun `a reply with no analyses has none`() {
        assertThat(analysesOf("{}")).isEmpty()
    }

    @Test
    fun `verdicts are equal when outcome and findings are`() {
        val one = analysesOf(reply(analysis("lint", found = """[{"rule": "NewApi", "line": 3}]"""))).verdicts()
        val same = analysesOf(reply(analysis("lint", found = """[{"line": 3, "rule": "NewApi"}]"""))).verdicts()
        val other = analysesOf(reply(analysis("lint", found = """[{"rule": "NewApi", "line": 4}]"""))).verdicts()

        assertThat(one).isEqualTo(same)
        assertThat(one).isNotEqualTo(other)
        assertThat(one.keys).containsExactly("lint")
    }

    @Test
    fun `a number is a numeric value, and 0 where there is none`() {
        val row = Json.parseToJsonElement("""{"micros": 1500, "name": "x", "none": null}""").jsonObject

        assertThat(row.number("micros")).isEqualTo(1500.0)
        assertThat(row.number("name")).isEqualTo(0.0)
        assertThat(row.number("none")).isEqualTo(0.0)
        assertThat(row.number("absent")).isEqualTo(0.0)
    }

    @Test
    fun `a listing names files relative to the worktree, without its blank lines`() {
        val fake = FakeWorker()
        val worktree = fake.files("a/A.kt", "B.kt")
        fake.home.resolve("files.txt").toFile().appendText("\n  \n")

        assertThat(
            listed(fake.home.resolve("files.txt"), worktree)
        ).containsExactly(worktree.resolve("a/A.kt"), worktree.resolve("B.kt")).inOrder()
    }

    @Test
    fun `a status gives the worker's process, memory and collection time`() {
        assertThat(pidOf(STATUS)).isEqualTo("4242")
        assertThat(pidOf("not running")).isNull()
        assertThat(pidOf("the pid 4242")).isNull()
        assertThat(memoryOf(STATUS)).isEqualTo(Memory(23, 2048, 7))
        assertThat(memoryOf("")).isEqualTo(Memory(0, 0, 0))
        assertThat(collectionMillisOf(STATUS)).isEqualTo(42)
        assertThat(collectionMillisOf("")).isEqualTo(0)
    }

    @Test
    fun `a check sends the content with its length in bytes`() {
        val fake = FakeWorker()

        val analyses = fake.client.check(Path.of("/w/A.kt"), "é\n")

        assertThat(fake.checked).containsExactly("/w/A.kt" to "é\n")
        assertThat(analyses.map { it.analyzer }).containsExactly("detekt", "spotless").inOrder()
    }

    @Test
    fun `a file's analyzers are in the order tables list them`() {
        val fake = FakeWorker()
        fake.answer = { _, _ -> reply(analysis("lint"), analysis("detekt"), analysis("spotless"), analysis("other")) }

        assertThat(fake.client.analyzers(Path.of("/w/A.kt"), "")).containsExactly("spotless", "detekt", "lint").inOrder()
    }

    @Test
    fun `the worker's process, tools and memory come from its status and from ps`() {
        val fake = FakeWorker()

        assertThat(fake.client.pid()).isEqualTo("4242")
        assertThat(fake.client.jdkTools()).isEqualTo(Path.of("/jdk/bin"))
        assertThat(fake.client.resident()).isEqualTo(2)
        assertThat(fake.client.memory()).isEqualTo(Memory(23, 2048, 7))
        assertThat(fake.client.collectionMillis()).isEqualTo(42)
        assertThat(fake.ran).containsExactly(listOf("ps", "-o", "comm=", "-p", "4242"), listOf("ps", "-o", "rss=", "-p", "4242")).inOrder()
    }

    @Test
    fun `a worker that is gone has no resident memory and no process`() {
        val fake = FakeWorker()
        fake.runs = { Ran(1, "", "") }

        assertThat(fake.client.resident()).isEqualTo(0)
        fake.status = ""
        assertThrows<IllegalStateException> { fake.client.pid() }
    }

    @Test
    fun `settling waits until no job is under way`() {
        val fake = FakeWorker()
        fake.status = STATUS.replace(" 0 jobs", " 2 jobs")
        val waiter = Thread { fake.client.settle() }.also { it.start() }

        waiter.join(100)
        assertThat(waiter.isAlive).isTrue()
        fake.status = STATUS
        waiter.join(5000)
        assertThat(waiter.isAlive).isFalse()
    }

    @Test
    fun `a worker that tells nothing ends the program`() {
        val fake = FakeWorker()

        fake.client.requireTelling()
        fake.status = STATUS.replace("mode ON", "mode OFF")
        val refusal = assertThrows<PrintMessage> { fake.client.requireTelling() }

        assertThat(refusal.statusCode).isEqualTo(1)
        assertThat(refusal.message).contains("bin/entangle mode on")
    }

    @Test
    fun `a command that fails cannot succeed`() {
        val fake = FakeWorker()
        fake.runs = { command -> if ("fail" in command) Ran(3, "", "no such thing") else Ran(0, "out", "") }

        assertThat(fake.client.succeed(listOf("ok"), input = "in")).isEqualTo("out")
        assertThat(fake.inputs).containsExactly("in")
        val failure = assertThrows<IllegalStateException> { fake.client.succeed(listOf("fail", "now")) }
        assertThat(failure).hasMessageThat().isEqualTo("fail now ended with 3:\nno such thing")
    }

    @Test
    fun `an event is posted to the port the worker wrote, and the start goes to the launcher`() {
        val fake = FakeWorker()
        val event = JsonObject(emptyMap())

        assertThat(fake.client.post(event)).isAtLeast(0.0)
        fake.client.start()

        assertThat(fake.posted).containsExactly("{}")
        assertThat(fake.client.hookUrl).isEqualTo(URI("http://127.0.0.1:47915/hook/claude"))
        assertThat(fake.started).isEqualTo(1)
        assertThat(fake.client.launcher).isEqualTo(fake.home.resolve("bin/entangle"))
        assertThat(fake.client.files).isEqualTo(fake.home.resolve("bench/todo-files.txt"))
        assertThat(fake.client.events).isEqualTo(fake.home.resolve("var/log/events.jsonl"))
    }
}
