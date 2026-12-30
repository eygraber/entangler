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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.LintOptions
import com.toasttab.entangler.analyzer.api.ManifestFacts
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.SourceFacts
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.lint.LintManifest
import com.toasttab.entangler.analyzer.lint.lintManifest
import com.toasttab.entangler.analyzer.lint.withFacts
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val MERGED_AT = 1_700_000_000_000L
private const val MANIFEST = "app/src/main/AndroidManifest.xml"
private const val MERGED = "app/build/merged/AndroidManifest.xml"
private const val VIBRATE = """<uses-permission android:name="android.permission.VIBRATE"/>"""
private const val CAMERA = """<uses-permission android:name="android.permission.CAMERA"/>"""
private const val LEVELS = """<uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>"""
private const val OPENING = """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.app">"""

private fun manifest(holds: String): String =
    """<manifest xmlns:android="http://schemas.android.com/apk/res/android">$holds</manifest>"""

/** A checkout with an `app` module that depends on a `lib` module, and the checkout whose build wrote the app's lint model. */
private class Manifests(
    val root: Path,
    val built: Path = root
) {
    val disk = Disk(Duration.ZERO, UNUSED, ::monotonic)
    val seen = mutableMapOf<Path, String>()

    fun write(relPath: String, holds: String, at: Long, under: Path = root) {
        val file = under.resolve(relPath)
        file.parent.createDirectories()
        file.writeText(holds)
        Files.setLastModifiedTime(file, FileTime.fromMillis(at))
    }

    fun given(library: Boolean, sources: List<String> = listOf("src/main/AndroidManifest.xml"), android: Boolean = true): LintManifest? {
        val facts = ManifestFacts("com.example.app", "26", "36", built.resolve(MERGED), built, sources)
        val options =
            LintOptions(
                emptyList(),
                warningsAsErrors = false,
                checkTestSources = false,
                severities = emptyMap(),
                ignoreTestSources = false,
                ignoreTestFixtures = false,
            )
        val classpath =
            ModuleClasspath(
                module = "app",
                test = false,
                android = android,
                boot = emptyList(),
                entries = emptyList(),
                friends = emptyList(),
                compileTarget = "android-36",
                manifest = facts.takeIf { android },
                lint = options,
                origin = built.resolve("app/build/model"),
                stamp = "",
                sources = emptyList(),
                compiled = 0,
                uses = listOf("lib"),
                modeled = true,
                checks = emptyList(),
                variant = "debug",
                library = library,
                facts = SourceFacts(SourceKind.MAIN, emptyList(), emptyList(), null, emptyList(), TestFolders.NONE, emptyList()),
                unbuilt = emptyList(),
                stale = emptyList(),
                generates = null,
                classes = ClassListing.of(emptyList(), Instant.EPOCH),
            )
        return lintManifest(root, classpath, disk, seen)
    }
}

class ManifestsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a manifest is given the package and SDK levels the build names, whatever it says of them itself`() {
        val facts = ManifestFacts("com.example.app", "26", "36", null, root, emptyList())

        val filled = withFacts("<manifest package=\"other\"><uses-sdk android:minSdkVersion=\"21\"/>$VIBRATE</manifest>", facts)

        assertThat(filled).isEqualTo("$OPENING$LEVELS$VIBRATE</manifest>\n")
        assertThrows<Exception> { withFacts("<resources/>", facts) }
        assertThrows<Exception> { withFacts("<manifest>", facts) }
    }

    @Test
    fun `a library is given its own manifest as it is now, and one without a manifest what the build names`() {
        val manifests = Manifests(root)
        manifests.write(MERGED, manifest(CAMERA), MERGED_AT)
        val without = manifests.given(library = true)!!
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT + 1_000)

        val given = manifests.given(library = true)!!

        assertThat(without.text).isEqualTo("$OPENING$LEVELS</manifest>\n")
        assertThat(without.unsure).isNull()
        assertThat(given.text).isEqualTo("$OPENING$LEVELS$VIBRATE</manifest>\n")
        assertThat(given.unsure).isNull()
        assertThat(given.reads).containsExactly(root.resolve(MANIFEST))
    }

    @Test
    fun `a library's manifest that cannot be read leaves what a build would merge unsure`() {
        val manifests = Manifests(root)
        manifests.write(MANIFEST, "<manifest>", MERGED_AT)

        assertThat(manifests.given(library = true)!!.unsure).isEqualTo("$MANIFEST cannot be read")
    }

    @Test
    fun `an application is given what a build merged while every manifest merged into it is as it was then`() {
        val manifests = Manifests(root)
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT - 1_000)
        manifests.write("lib/src/main/AndroidManifest.xml", manifest(CAMERA), MERGED_AT - 1_000)
        manifests.write(MERGED, manifest(VIBRATE + CAMERA), MERGED_AT)

        val given = manifests.given(library = false)!!

        assertThat(given.text).isEqualTo(manifest(VIBRATE + CAMERA))
        assertThat(given.unsure).isNull()
        assertThat(given.reads)
            .containsExactly(root.resolve(MANIFEST), root.resolve("lib/src/main/AndroidManifest.xml"), root.resolve(MERGED))
            .inOrder()
    }

    @Test
    fun `an application's merged manifest is unsure once its own manifest or one of a module it uses was written after it`() {
        val own = Manifests(root.resolve("own"))
        own.write(MERGED, manifest(""), MERGED_AT)
        own.write(MANIFEST, manifest(VIBRATE), MERGED_AT + 1_000)
        val used = Manifests(root.resolve("used"))
        used.write(MERGED, manifest(""), MERGED_AT)
        used.write("lib/src/main/AndroidManifest.xml", manifest(CAMERA), MERGED_AT + 1_000)

        assertThat(own.given(library = false)!!.unsure).isEqualTo("$MANIFEST has changed since a build merged it")
        assertThat(own.given(library = false)!!.text).isEqualTo(manifest(""))
        assertThat(used.given(library = false)!!.unsure).isEqualTo("lib/src/main/AndroidManifest.xml has changed since a build merged it")
    }

    @Test
    fun `a manifest written again with what it held when the build merged it leaves the merged manifest sure`() {
        val manifests = Manifests(root)
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT - 1_000)
        manifests.write(MERGED, manifest(VIBRATE), MERGED_AT)
        val merged = manifests.given(library = false)!!
        manifests.write(MANIFEST, manifest(CAMERA), MERGED_AT + 1_000)
        val changed = manifests.given(library = false)!!
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT + 2_000)

        val restored = manifests.given(library = false)!!

        assertThat(merged.unsure).isNull()
        assertThat(changed.unsure).isEqualTo("$MANIFEST has changed since a build merged it")
        assertThat(restored.unsure).isNull()
    }

    @Test
    fun `a manifest another checkout merged is unsure when this checkout's manifest holds something else`() {
        val same = Manifests(root.resolve("same"), root.resolve("built"))
        val other = Manifests(root.resolve("other"), root.resolve("built"))
        same.write(MANIFEST, manifest(VIBRATE), MERGED_AT - 1_000, same.built)
        same.write(MERGED, manifest(VIBRATE), MERGED_AT, same.built)
        same.write(MANIFEST, manifest(VIBRATE), MERGED_AT + 1_000)
        other.write(MANIFEST, manifest(CAMERA), MERGED_AT - 1_000)

        assertThat(same.given(library = false)!!.unsure).isNull()
        assertThat(other.given(library = false)!!.unsure).isEqualTo("$MANIFEST has changed since a build merged it")
    }

    @Test
    fun `an application no build has merged the manifests of is given its own, unsure, and so is a library with several`() {
        val manifests = Manifests(root)
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT)
        manifests.write("app/src/debug/AndroidManifest.xml", manifest(CAMERA), MERGED_AT)

        val application = manifests.given(library = false)!!
        val several = manifests.given(library = true, sources = listOf("src/main/AndroidManifest.xml", "src/debug/AndroidManifest.xml"))!!

        assertThat(application.text).isEqualTo("$OPENING$LEVELS$VIBRATE</manifest>\n")
        assertThat(application.unsure).isEqualTo("no build has merged the manifests of app")
        assertThat(several.unsure).isEqualTo("no build has merged the manifests of app")
    }

    @Test
    fun `a module that is not an Android one has no manifest`() {
        assertThat(Manifests(root).given(library = true, android = false)).isNull()
    }
}
