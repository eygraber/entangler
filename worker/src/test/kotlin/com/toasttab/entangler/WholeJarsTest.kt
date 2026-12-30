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
import com.toasttab.entangler.analyzer.api.WholeJars
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/** Writes a jar at [jar] that holds [text] in one entry, over what is there. */
internal fun jarOf(jar: Path, text: String): Path {
    JarOutputStream(jar.outputStream()).use { out ->
        out.putNextEntry(JarEntry("rules/Rule.class"))
        out.write(text.toByteArray())
        out.closeEntry()
    }
    return jar
}

class WholeJarsTest {
    private val directory = Files.createTempDirectory("whole")
    private val copies = directory.resolve("copies")
    private val whole = WholeJars(Disk(Duration.ZERO, UNUSED, ::monotonic), copies)

    @Test
    fun `a jar is copied under the name of what it holds, and the copy is given again while the jar stays as it is`() {
        val jar = jarOf(directory.resolve("checks.jar"), "first")
        val same = jarOf(directory.resolve("same.jar"), "first")

        val copy = whole.of(jar)

        assertThat(copy!!.parent).isEqualTo(copies)
        assertThat(copy.readBytes()).isEqualTo(jar.readBytes())
        assertThat(whole.of(jar)).isEqualTo(copy)
        assertThat(whole.of(same)).isEqualTo(copy)
    }

    @Test
    fun `a jar made again in place gets another copy, and the first stays as it was`() {
        val jar = jarOf(directory.resolve("checks.jar"), "first")
        val before = jar.readBytes()
        val first = whole.of(jar)

        jarOf(jar, "second, and longer")
        val second = whole.of(jar)

        assertThat(second).isNotEqualTo(first)
        assertThat(first!!.readBytes()).isEqualTo(before)
        assertThat(second!!.readBytes()).isEqualTo(jar.readBytes())
    }

    @Test
    fun `a jar that is not there, is cut short or holds other bytes than it lists is no whole jar, and leaves nothing behind`() {
        val made = jarOf(directory.resolve("made.jar"), "an entry long enough to cut and to overwrite a part of").readBytes()
        val short = directory.resolve("short.jar").also { it.writeBytes(made.copyOf(made.size / 2)) }
        val place = made.indexOf('R'.code.toByte()) + "Rule.class".length
        val rewritten = directory.resolve("rewritten.jar").also { it.writeBytes(made.copyOf().also { bytes -> bytes[place + 4] = 0 }) }

        assertThat(whole.of(directory.resolve("missing.jar"))).isNull()
        assertThat(whole.of(short)).isNull()
        assertThat(whole.of(rewritten)).isNull()
        assertThat(Files.list(copies).use { files -> files.map { it.name }.toList() }).isEmpty()
    }
}
