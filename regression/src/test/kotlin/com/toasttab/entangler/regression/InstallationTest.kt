package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private fun checkout(): Path {
    val home = Files.createTempDirectory("installation").toRealPath()
    home.resolve("bin").createDirectories().resolve("entangle").also { it.writeText("#!/bin/sh\n") }.toFile().setExecutable(true)
    return home
}

class InstallationTest {
    @Test
    fun `the installation above a path is the closest directory with a launcher`() {
        val home = checkout()
        val classes = home.resolve("regression/build/classes/kotlin/main").createDirectories()

        assertThat(Installation.above(classes).home).isEqualTo(home)
        assertThat(Installation.above(home).home).isEqualTo(home)
        assertThat(Installation.above(home.resolve("regression/build/install/regression/lib/regression.jar")).home).isEqualTo(home)
    }

    @Test
    fun `an installation is known by its real path`() {
        val home = checkout()
        val link = Files.createSymbolicLink(home.resolveSibling("${home.fileName}-link"), home)

        assertThat(Installation.above(link.resolve("regression")).home).isEqualTo(home)
    }

    @Test
    fun `a path with no launcher above it is in no installation`() {
        assertThrows<IllegalStateException> { Installation.above(Files.createTempDirectory("elsewhere")) }
    }

    @Test
    fun `an installation's files are under its home`() {
        val installation = Installation(Path.of("/opt/entangler"))

        assertThat(installation.socket.toString()).isEqualTo("/opt/entangler/var/run/worker.sock")
        assertThat(installation.launcher.toString()).isEqualTo("/opt/entangler/bin/entangle")
        assertThat(installation.events.toString()).isEqualTo("/opt/entangler/var/log/events.jsonl")
        assertThat(installation.fixture.toString()).isEqualTo("/opt/entangler/regression/todo")
        assertThat(installation.main.toString()).isEqualTo("/opt/entangler/var/regression/todo")
        assertThat(installation.worktree.toString()).isEqualTo("/opt/entangler/var/regression/todo-work")
    }
}
