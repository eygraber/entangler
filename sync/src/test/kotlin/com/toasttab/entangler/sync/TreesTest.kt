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

package com.toasttab.entangler.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class TreesTest {
    private val checkout = Checkout()
    private val project = checkout.project
    private val reader = checkout.reader()

    private fun paths(held: Any?): List<Any?> =
        reader.trees(held).map { it["path"] }

    @Test
    fun `a tree is its directory and the patterns that narrow it`() {
        val tree = project.fileTree("src") { it.include("**/*.kt").exclude("**/generated/**") }

        assertThat(reader.trees(tree)).containsExactly(
            mapOf(
                "path" to "src",
                "includes" to listOf("**/*.kt"),
                "excludes" to listOf("**/generated/**")
            )
        )
        assertThat(reader.trees(project.fileTree("src"))).containsExactly(mapOf("path" to "src"))
    }

    @Test
    fun `a set of source directories is each directory`() {
        val sources = project.objects.sourceDirectorySet("main", "main")
        sources.srcDirs("src/main/kotlin", "src/main/java")

        assertThat(reader.trees(sources)).containsExactly(mapOf("path" to "src/main/kotlin"), mapOf("path" to "src/main/java"))
    }

    @Test
    fun `a set of source directories keeps the patterns that narrow it, its own and its filter's`() {
        val sources = project.objects.sourceDirectorySet("main", "main")
        sources.srcDirs("src/main/kotlin")
        sources.exclude("**/generated/**")
        sources.filter.include("**/*.kt").exclude("**/scratch/**")

        assertThat(reader.trees(sources)).containsExactly(
            mapOf(
                "path" to "src/main/kotlin",
                "includes" to listOf("**/*.kt"),
                "excludes" to listOf("**/generated/**", "**/scratch/**")
            )
        )
    }

    @Test
    fun `what is narrowed by more than patterns tell is reported as inexact`() {
        val twice = project.objects.sourceDirectorySet("main", "main")
        twice.srcDirs("src/main/kotlin")
        twice.include("**/api/**")
        twice.filter.include("**/*.kt")
        val tested = project.fileTree("src") { it.include { element -> element.name.startsWith("A") } }

        assertThat(reader.trees(twice)).containsExactly(mapOf("path" to "src/main/kotlin", "includes" to listOf("**/api/**"), "inexact" to true))
        assertThat(reader.trees(tested)).containsExactly(mapOf("path" to "src", "inexact" to true))
    }

    @Test
    fun `a collection is whatever it was built from`() {
        val built = project.files("a.txt", File(checkout.root, "b.txt"), checkout.root.toPath().resolve("c.txt"), listOf("d.txt", "e.txt"))
        built.from(project.layout.projectDirectory.file("f.txt"), project.provider { "g.txt" }, project.fileTree("h"))

        assertThat(paths(built)).containsExactly("a.txt", "b.txt", "c.txt", "d.txt", "e.txt", "f.txt", "g.txt", "h").inOrder()
    }

    @Test
    fun `collections joined together are read one by one, so a tree among them keeps its patterns`() {
        val joined = project.fileTree("src") { it.include("*.kt") } + project.files("notes.txt")

        assertThat(
            reader.trees(joined)
        )
            .containsExactly(mapOf("path" to "src", "includes" to listOf("*.kt")), mapOf("path" to "notes.txt"))
            .inOrder()
    }

    @Test
    fun `a collection that does not say what it was built from is its files`() {
        checkout.file("kept/a.txt")
        checkout.file("kept/b.md")
        val filtered = project.files("kept/a.txt", "kept/b.md").filter { it.name.endsWith(".txt") }

        assertThat(paths(filtered)).containsExactly("kept/a.txt")
    }

    @Test
    fun `a provider with no value, one that fails and something that names no file are nothing`() {
        val held = listOf(project.provider<String> { null }, project.provider<String> { error("not known yet") }, 42, null)

        assertThat(reader.trees(held)).isEmpty()
    }

    @Test
    fun `a directory held twice is reported once, and a file outside the checkout by its whole path`() {
        val outside = File(checkout.root.parentFile, "elsewhere.txt")

        assertThat(paths(listOf("src", project.file("src"), outside))).containsExactly("src", outside.canonicalPath).inOrder()
        assertThat(paths(checkout.root)).containsExactly("")
    }
}
