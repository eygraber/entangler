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
import org.gradle.api.DefaultTask
import org.junit.jupiter.api.Test

/** Reads a section for a project that has an extension named `marked`, whose value it reports, and shares when that is `shared`. */
class Marked : SectionReader {
    override val id: String = "marked"
    override val owns: List<String> = listOf("com.toasttab.entangler.sync.Marking")

    override fun read(reader: ProjectReader): Section? {
        val mark = reader.project.extensions.findByName("marked") ?: return null
        reader.analysis["mark"] = id
        if (mark != "shared") {
            return section(entry("mark" to mark))
        }
        return object : Section {
            override val shared: Map<String, String> = mapOf("one" to "{}")

            override fun entry(graph: TaskGraph): Entry =
                entry("checked" to graph.checked.toList())
        }
    }
}

/** Stands in for a task of the plugin [Marked] reads. */
abstract class MarkingTask : DefaultTask()

class SectionReaderTest {
    private val checkout = Checkout()
    private val project = checkout.project

    @Test
    fun `a reader on the classpath has its section in the model under its id`() {
        project.extensions.add("marked", "here")

        val model = checkout.reader().read()

        assertThat(parsed(model.project).at("sections")).containsExactly("marked", mapOf("mark" to "here"))
        assertThat(model.shared).isEmpty()
    }

    @Test
    fun `a section says what it holds once the tasks are known, and what it shares goes under its id`() {
        project.extensions.add("marked", "shared")
        project.tasks.register("mark")
        project.tasks.register("check") { it.dependsOn("mark") }

        val model = checkout.reader().read()

        assertThat(parsed(model.project).at("sections").at("marked")["checked"]).isEqualTo(listOf("check", "mark"))
        assertThat(parsed(model.project).at("tasks")).containsExactly("mark", listOf("marked"), "check", listOf("marked"))
        assertThat(model.shared).containsExactly("marked", mapOf("one" to "{}"))
    }

    @Test
    fun `a task of a type a reader owns is not created to see what it leads to`() {
        project.extensions.add("marked", "here")
        project.tasks.register("mark")
        project.tasks.register("owned", MarkingTask::class.java) { it.dependsOn("mark") }
        project.tasks.register("other") { it.dependsOn("mark") }

        assertThat(parsed(checkout.reader().read().project).at("tasks").keys).containsExactly("mark", "other")
    }
}
