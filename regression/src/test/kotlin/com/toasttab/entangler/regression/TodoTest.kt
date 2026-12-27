package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Installation
import org.junit.jupiter.api.Test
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

class TodoTest {
    @Test
    fun `the app and its checkouts are under the installation's home`() {
        val todo = Todo(Installation(Path.of("/opt/entangler")))

        assertThat(todo.fixture.toString()).isEqualTo("/opt/entangler/regression/todo")
        assertThat(todo.main.toString()).isEqualTo("/opt/entangler/var/regression/todo")
        assertThat(todo.worktree.toString()).isEqualTo("/opt/entangler/var/regression/todo-work")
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
