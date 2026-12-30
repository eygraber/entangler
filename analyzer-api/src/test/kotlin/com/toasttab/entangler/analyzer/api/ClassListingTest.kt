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

package com.toasttab.entangler.analyzer.api

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

private const val WRITTEN = 1_700_000_000_000L
private val LONG_AFTER: Instant = Instant.ofEpochMilli(WRITTEN + 60_000)
private val JUST_AFTER: Instant = Instant.ofEpochMilli(WRITTEN + 1_000)

/** A class directory with two classes in a nested package and a module marker, all written at [WRITTEN] as its directories were. */
private class Compiled {
    val classes: Path = Files.createTempDirectory("class-listing").toRealPath().resolve("classes")
    val nested: Path = classes.resolve("app/deep")
    val kept: Path = write("app/deep/Kept.class", "kept")
    val gone: Path = write("app/deep/Gone.class", "gone")
    val marker: Path = write("META-INF/app.kotlin_module", "module")

    init {
        write("META-INF/MANIFEST.MF", "manifest")
        settle()
    }

    fun write(relPath: String, holds: String, at: Long = WRITTEN): Path =
        classes.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText(holds)
            Files.setLastModifiedTime(it, FileTime.fromMillis(at))
        }

    /** Gives every directory the time [WRITTEN], as when nothing was added to one or removed from it since. */
    fun settle() {
        Files.walk(classes).use { files ->
            files.filter(Files::isDirectory).forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(WRITTEN)) }
        }
    }

    fun listed(now: Instant = LONG_AFTER): ClassListing =
        ClassListing.of(listOf(classes), now)
}

class ClassListingTest {
    @Test
    fun `a class directory nothing was written to holds what it was listed with, and is named the same when listed again`() {
        val compiled = Compiled()
        val listed = compiled.listed()

        assertThat(listed.current()).isTrue()
        assertThat(compiled.listed(JUST_AFTER).current()).isTrue()
        assertThat(compiled.listed().contents).isEqualTo(listed.contents)
        assertThat(compiled.listed()).isEqualTo(listed)
    }

    @Test
    fun `a class deleted from a nested package is seen, and names the directory anew`() {
        val compiled = Compiled()
        val listed = compiled.listed()

        compiled.gone.deleteExisting()

        assertThat(listed.current()).isFalse()
        assertThat(compiled.listed().contents).isNotEqualTo(listed.contents)
    }

    @Test
    fun `a class added to a nested package or to a new one is seen, and names the directory anew`() {
        val added = Compiled()
        val packaged = Compiled()
        val listings = listOf(added.listed(), packaged.listed())

        added.write("app/deep/Added.class", "added")
        packaged.write("app/other/Added.class", "added")

        assertThat(listings.map { it.current() }).containsExactly(false, false)
        assertThat(listOf(added.listed(), packaged.listed()).map { it.contents }).containsNoneIn(listings.map { it.contents })
    }

    @Test
    fun `a module marker written again is seen though no directory changed, and names the directory anew`() {
        val compiled = Compiled()
        val listed = compiled.listed()

        Files.setLastModifiedTime(compiled.marker, FileTime.fromMillis(WRITTEN + 9_000))

        assertThat(listed.current()).isFalse()
        assertThat(compiled.listed().contents).isNotEqualTo(listed.contents)
    }

    @Test
    fun `a class written again in place names the directory anew, and is seen in a directory listed just after it was written`() {
        val compiled = Compiled()
        val settled = compiled.listed()
        val unsettled = compiled.listed(JUST_AFTER)

        Files.setLastModifiedTime(compiled.kept, FileTime.fromMillis(WRITTEN + 9_000))
        val later = compiled.listed()
        compiled.write("app/deep/Kept.class", "longer", WRITTEN + 9_000)
        compiled.settle()

        assertThat(later.contents).isNotEqualTo(settled.contents)
        assertThat(compiled.listed().contents).isNotIn(listOf(settled.contents, later.contents))
        assertThat(unsettled.current()).isFalse()
        assertThat(settled.current()).isTrue()
    }

    @Test
    fun `a class added within the step of the clock a directory was listed in is seen though the directory's time stays as it was`() {
        val compiled = Compiled()
        val listed = compiled.listed(JUST_AFTER)

        compiled.write("app/deep/Added.class", "added")
        compiled.settle()

        assertThat(listed.current()).isFalse()
    }

    @Test
    fun `a jar is not read, and an entry that is no directory is listed as that until a build makes it one`() {
        val compiled = Compiled()
        val jar = compiled.classes.resolveSibling("lib.jar").also { it.writeText("first") }
        val unbuilt = compiled.classes.resolveSibling("unbuilt")
        val file = compiled.classes.resolveSibling("classes.txt").also { it.writeText("no directory") }
        val listed = ClassListing.of(listOf(compiled.classes, jar, unbuilt, file), LONG_AFTER)

        jar.writeText("rebuilt, and longer")
        val rebuilt = listed.current()
        unbuilt.resolve("app").createDirectories().resolve("New.class").writeText("new")

        assertThat(rebuilt).isTrue()
        assertThat(listed.current()).isFalse()
        assertThat(ClassListing.of(listOf(jar), LONG_AFTER)).isEqualTo(ClassListing.of(emptyList(), LONG_AFTER))
    }

    @Test
    fun `a class directory that is deleted no longer holds what it was listed with`() {
        val compiled = Compiled()
        val listed = compiled.listed()

        compiled.classes.toFile().deleteRecursively()

        assertThat(listed.current()).isFalse()
        assertThat(compiled.listed().current()).isTrue()
    }

    @Test
    fun `two listings together hold what they were listed with only while both do`() {
        val one = Compiled()
        val other = Compiled()
        val both = one.listed() + other.listed()

        val before = both.current()
        other.gone.deleteExisting()

        assertThat(before).isTrue()
        assertThat(both.current()).isFalse()
        assertThat(both.contents).isNotIn(listOf(one.listed().contents, other.listed().contents))
        assertThat(one.listed().contents).isNotEqualTo(other.listed().contents)
    }

    @Test
    fun `a package that cannot be listed, or whose files cannot be read, is named as that and not as an empty one`() {
        val compiled = Compiled()
        val before = compiled.listed().contents

        Files.setPosixFilePermissions(compiled.nested, PosixFilePermissions.fromString("--x------"))
        val unlisted = compiled.listed().contents
        Files.setPosixFilePermissions(compiled.nested, PosixFilePermissions.fromString("r--------"))
        val unread = compiled.listed().contents
        Files.setPosixFilePermissions(compiled.nested, PosixFilePermissions.fromString("rwx------"))
        compiled.kept.deleteExisting()
        compiled.gone.deleteExisting()

        assertThat(listOf(before, unlisted, unread, compiled.listed().contents).distinct()).hasSize(4)
    }
}
