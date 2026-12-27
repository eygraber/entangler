package com.toasttab.entangler.regression

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.succeed
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private fun tree(vararg files: Pair<String, String>): Path {
    val root = Files.createTempDirectory("todo")
    files.forEach { (name, content) -> root.resolve(name).also { it.parent.createDirectories() }.writeText(content) }
    return root
}

private fun sha256(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

private fun git(directory: Path, vararg words: String): String =
    succeed(listOf("git", "-C", directory.toString()) + IDENTITY + words)

private val IDENTITY = listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false")

private fun repository(vararg files: Pair<String, String>): Path {
    val main = tree(*files).toRealPath()
    git(main, "init", "--quiet", "--initial-branch", "main")
    git(main, "add", "--all")
    git(main, "commit", "--quiet", "--no-verify", "--message", "First")
    return main
}

private fun worktree(main: Path): Path {
    val worktree = Files.createTempDirectory("todo").toRealPath().resolve("work")
    git(main, "worktree", "add", "--quiet", "-b", "work", worktree.toString())
    return worktree
}

private fun todo(): Todo =
    Todo(Installation(Path.of("/opt/entangler")))

class TodoTest {
    @Test
    fun `the app and its checkouts are under the installation's home`() {
        val todo = todo()

        assertThat(todo.fixture.toString()).isEqualTo("/opt/entangler/regression/todo")
        assertThat(todo.main.toString()).isEqualTo("/opt/entangler/var/regression/todo")
        assertThat(todo.worktree.toString()).isEqualTo("/opt/entangler/var/regression/todo-work")
    }

    @Test
    fun `the main checkout of a second worktree is the checkout its repository was made in`() {
        val main = repository("a.txt" to "1")

        assertThat(todo().mainCheckout(worktree(main))).isEqualTo(main)
        assertThat(todo().mainCheckout(main)).isEqualTo(main)
    }

    @Test
    fun `a worktree with no changes and no scratch file is not refused`() {
        todo().refuseChanged(worktree(repository("a.txt" to "1")))
    }

    @Test
    fun `a worktree with changes of its own is refused with what changed`() {
        val worktree = worktree(repository("a.txt" to "1"))
        worktree.resolve("a.txt").writeText("2")
        worktree.resolve("b.txt").writeText("3")

        val thrown = assertThrows<PrintMessage> { todo().refuseChanged(worktree) }

        assertThat(thrown).hasMessageThat().isEqualTo("$worktree has changes of its own. Use a worktree with none:\nM a.txt\n?? b.txt")
        assertThat(thrown.statusCode).isEqualTo(1)
        assertThat(thrown.printError).isTrue()
    }

    @Test
    fun `a worktree with many changes is refused with the first four hundred characters of them`() {
        val worktree = worktree(repository("a.txt" to "1"))
        (10..99).forEach { worktree.resolve("new-$it.txt").writeText("") }

        val thrown = assertThrows<PrintMessage> { todo().refuseChanged(worktree) }

        assertThat(thrown.message?.substringAfter(":\n")).isEqualTo((10..99).joinToString("\n") { "?? new-$it.txt" }.take(400))
    }

    @Test
    fun `a worktree whose scratch file exists unseen by git is refused`() {
        val worktree = worktree(repository(".gitignore" to "${Scratch.NAME}.kt\n"))
        worktree.resolve(Scratch.RELATIVE).also { it.parent.createDirectories() }.writeText(Scratch.CLEAN)

        val thrown = assertThrows<PrintMessage> { todo().refuseChanged(worktree) }

        assertThat(thrown).hasMessageThat().isEqualTo("app/src/main/kotlin/com/example/todo/EntanglerRegression.kt exists already")
        assertThat(thrown.statusCode).isEqualTo(1)
    }

    @Test
    fun `a directory hashes as each file's path and content, in the order of the directories' paths and then the files' names`() {
        val root = tree("b.txt" to "2", "a.txt" to "1", "app/src/Main.kt" to "4", "app-x/y.txt" to "5", "app/build.gradle.kts" to "3")
        root.resolve("empty").createDirectories()

        assertThat(hash(root)).isEqualTo(sha256("a.txt1b.txt2app/build.gradle.kts3app-x/y.txt5app/src/Main.kt4"))
    }

    @Test
    fun `an empty directory hashes as nothing`() {
        assertThat(hash(tree())).isEqualTo(sha256(""))
    }

    @Test
    fun `a file's content, its name and its directory each change the hash`() {
        val hashes =
            listOf(
                tree("app/a.txt" to "1"),
                tree("app/a.txt" to "2"),
                tree("app/b.txt" to "1"),
                tree("lib/a.txt" to "1"),
            ).map { hash(it) }

        assertThat(hashes).containsNoDuplicates()
    }

    @Test
    fun `a file reached through a link is hashed and a directory reached through one is not`() {
        val root = tree("real/a.txt" to "1")
        Files.createSymbolicLink(root.resolve("linked"), root.resolve("real"))
        Files.createSymbolicLink(root.resolve("real/b.txt"), root.resolve("real/a.txt"))

        assertThat(hash(root)).isEqualTo(sha256("real/a.txt1real/b.txt1"))
    }
}
