package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

private val INSTALLED = "a".repeat(40)
private val NEWER = "b".repeat(40)
private val NEWEST = "c".repeat(40)
private val HOUR = Duration.ofHours(1)

private class Repository(
    var main: String?
) {
    var lookups = 0
    var now: Instant = Instant.EPOCH + Duration.ofHours(10)
    val cache: Path = Files.createTempDirectory("updates").resolve("var/update.json")

    fun updates(stamp: String?): Updates =
        Updates(stamp, cache, { now }) {
            lookups++
            main
        }
}

class UpdatesTest {
    @Test
    fun `says nothing when main is the installed commit`() {
        val updates = Repository(INSTALLED).updates(INSTALLED)

        updates.refresh()

        assertThat(updates.difference()).isNull()
    }

    @Test
    fun `names both commits when main differs`() {
        val updates = Repository(NEWER).updates("$INSTALLED\n")

        updates.refresh()

        assertThat(updates.difference()).isEqualTo("entangler on main (bbbbbbb) differs from this installation (aaaaaaa)")
    }

    @Test
    fun `looks main up again after an hour`() {
        val repository = Repository(NEWER)
        val updates = repository.updates(INSTALLED)
        updates.refresh()
        repository.now += HOUR - Duration.ofMillis(1)
        updates.refresh()
        assertThat(repository.lookups).isEqualTo(1)

        repository.main = NEWEST
        repository.now += Duration.ofMillis(1)
        updates.refresh()

        assertThat(repository.lookups).isEqualTo(2)
        assertThat(updates.difference()).isEqualTo("entangler on main (ccccccc) differs from this installation (aaaaaaa)")
    }

    @Test
    fun `a lookup that fails keeps the last answer and waits an hour`() {
        val repository = Repository(NEWER)
        val updates = repository.updates(INSTALLED)
        updates.refresh()
        repository.main = null
        repository.now += HOUR

        updates.refresh()
        updates.refresh()

        assertThat(repository.lookups).isEqualTo(2)
        assertThat(updates.difference()).isEqualTo("entangler on main (bbbbbbb) differs from this installation (aaaaaaa)")
    }

    @Test
    fun `the answer outlives the worker for the same build`() {
        val repository = Repository(NEWER)
        repository.updates(INSTALLED).refresh()

        val restarted = repository.updates(INSTALLED)
        restarted.refresh()

        assertThat(repository.lookups).isEqualTo(1)
        assertThat(restarted.difference()).isEqualTo("entangler on main (bbbbbbb) differs from this installation (aaaaaaa)")
    }

    @Test
    fun `a new build looks main up at once and forgets the old answer`() {
        val repository = Repository(NEWER)
        repository.updates(INSTALLED).refresh()
        repository.main = null

        val upgraded = repository.updates(NEWER)
        assertThat(upgraded.difference()).isNull()
        upgraded.refresh()

        assertThat(repository.lookups).isEqualTo(2)
        assertThat(upgraded.difference()).isNull()
    }

    @Test
    fun `a build without a commit looks nothing up`() {
        val repository = Repository(NEWER)

        for (stamp in listOf(null, "", "HEAD")) {
            val updates = repository.updates(stamp)
            updates.refresh()
            assertThat(updates.difference()).isNull()
        }

        assertThat(repository.lookups).isEqualTo(0)
    }

    @Test
    fun `an answer that is not a commit is ignored`() {
        val updates = Repository("fatal: could not read from remote repository").updates(INSTALLED)

        updates.refresh()

        assertThat(updates.difference()).isNull()
    }

    @Test
    fun `a session is told once, and again when main moves`() {
        val repository = Repository(NEWER)
        val updates = repository.updates(INSTALLED)
        updates.refresh()

        assertThat(updates.tell("one")).isEqualTo(updates.difference())
        assertThat(updates.tell("one")).isNull()
        assertThat(updates.tell("two")).isEqualTo(updates.difference())

        repository.main = NEWEST
        repository.now += HOUR
        updates.refresh()

        assertThat(updates.tell("one")).isEqualTo("entangler on main (ccccccc) differs from this installation (aaaaaaa)")
    }
}
