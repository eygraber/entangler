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

package com.toasttab.entangler.analyzer.spotless.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectInputStream
import java.nio.file.Files

class FreezerTest {
    private val root = Files.createTempDirectory("freezer").toRealPath().toFile()
    private val fetched = Files.createTempFile("fetched", ".jar").toRealPath().toFile()

    private fun frozen(held: Any): Pair<Freezer, Any> {
        val bytes = ByteArrayOutputStream()
        val freezer = Freezer(bytes, listOf(root.path))
        freezer.use { it.writeObject(held) }
        return freezer to ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
    }

    @Test
    fun `a file inside the checkout is written under the mark that stands for the checkout`() {
        val (freezer, read) = frozen(listOf(File(root, "config/rules.yml"), root, "${root.path}/.editorconfig", root.path))

        assertThat(read).isEqualTo(
            listOf(
                File("/@entangler-checkout@/config/rules.yml"),
                File("/@entangler-checkout@"),
                "/@entangler-checkout@/.editorconfig",
                "/@entangler-checkout@"
            )
        )
        assertThat(freezer.local).containsExactly("", ".editorconfig", "config/rules.yml").inOrder()
        assertThat(freezer.fetched).isEmpty()
    }

    @Test
    fun `a file outside the checkout is written as it is and noted as fetched, whether held as a file or as its path`() {
        val other = File(fetched.parentFile, "other.jar")
        val (freezer, read) = frozen(listOf(fetched.path, other))

        assertThat(read).isEqualTo(listOf(fetched.path, other))
        assertThat(freezer.fetched).containsExactly(fetched.path, other.path)
        assertThat(freezer.local).isEmpty()
    }

    @Test
    fun `a string that names no file, a path that is not there and a relative file are left alone`() {
        val held = listOf("ktlint", "/no/such/file.jar", File("relative.txt"), "${root.path}-sibling/a.txt")
        val (freezer, read) = frozen(held)

        assertThat(read).isEqualTo(held)
        assertThat(freezer.local).isEmpty()
        assertThat(freezer.fetched).isEmpty()
    }
}
